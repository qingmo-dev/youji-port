#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <elf.h>
#include <cstdio>
#include <cstdlib>
#include <sys/socket.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <fcntl.h>
#include <unistd.h>
#include <time.h>
#include <cstdint>
#include <cstring>
#include <cmath>
#include <algorithm>
#include <map>
#include <dirent.h>
#include <cstdio>
#include <set>
#include <mutex>
#include <string>
#include <vector>
#include "dobby.h"
#include "step_clock.h"
#include "step_delivery.h"

// AOSP sensors_event_t wire ABI used by SensorService and BitTube (104 bytes).
struct Event {
    int32_t version, sensor, type, reserved0;
    int64_t timestamp;
    union { float data[16]; uint64_t stepCounter; } value;
    uint32_t flags, reserved1[3];
};
static_assert(sizeof(Event) == 104, "sensor event ABI");
using Activate = int (*)(void*, void*, int, int);
using Write = ssize_t (*)(void*, const void*, size_t);
using GetFd = int (*)(const void*);
using DecStrong = void (*)(const void*, const void*);
// 诊断：记录最近 24 次 activate/deactivate（uid, handle, type, active）
struct SensorCall { int uid; int handle; int type; int active; };
static SensorCall callLog[24];
static int callHead = 0;
static int callTotal = 0;
static void recordCall(int uid, int handle, int type, int active) {
    callLog[callHead].uid = uid;
    callLog[callHead].handle = handle;
    callLog[callHead].type = type;
    callLog[callHead].active = active;
    callHead = (callHead + 1) % 24;
    if (callTotal < 24) ++callTotal;
}

static Activate originalActivate;
static Write originalWrite;
static GetFd getSendFd;
static DecStrong decStrong;
static std::mutex mutex;
static std::map<int, int> sensorTypes;

// 统一对外暴露的步数 handle：所有连接统一使用，避免 App 把不同 handle
// 当成多个传感器重复累加（ColorOS/MTK 上一条 App 会注册 5-10 个 step handle）。
static int canonicalStepHandle = -1;
struct Channel {
    int fd;
    std::map<int, int> handles;
    wander::StepDelivery<Event> pending;
    uid_t uid = 0;
    unsigned long long sent = 0;
    unsigned long long seq = 0;
    int lastType = 0;   // 诊断：最近一次下发的传感器类型
};

// 连接优先级：带 step counter(19) > step detector(18) > 其它。
// App 每条 listener 各开一条连接，只有真正计步那条才有 19/18。
static int channelRank(const Channel& ch) {
    int rank = 1;
    for (const auto& entry : ch.handles) {
        if (entry.second == 19) return 3;
        if (entry.second == 18) rank = 2;
    }
    return rank;
}
static std::map<void*, Channel> channels;
static unsigned long long channelSeq = 0;

// 取当前 binder 调用方 uid：同一个 App 的多个 listener 会开多条连接，
// 只喂给同一 uid 的第一条连接，避免 App 内部把多份事件相加。
typedef void* (*ThreadSelf)();
typedef unsigned int (*GetCallingUid)(void*);
static ThreadSelf threadSelf = nullptr;
static GetCallingUid getCallingUid = nullptr;
// 兜底：把 BitTube fd 指向的 socket inode 到 /proc 里反查所属进程的 uid
static uid_t uidBySocketFd(int fd) {
    char link[128], target[256];
    snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
    ssize_t n = readlink(link, target, sizeof(target) - 1);
    if (n <= 0) return 0;
    target[n] = 0;
    if (!strstr(target, "socket:")) return 0;
    char inode[32]; snprintf(inode, sizeof(inode), "socket:[%s", strchr(target, '[') + 1);
    char* close = strchr(inode, ']'); if (close) *close = 0;
    DIR* proc = opendir("/proc");
    if (!proc) return 0;
    uid_t found = 0;
    struct dirent* de;
    while ((de = readdir(proc))) {
        if (de->d_name[0] < '0' || de->d_name[0] > '9') continue;
        char fdDir[64]; snprintf(fdDir, sizeof(fdDir), "/proc/%s/fd", de->d_name);
        DIR* fds = opendir(fdDir);
        if (!fds) continue;
        struct dirent* fe;
        while ((fe = readdir(fds))) {
            char p2[128]; snprintf(p2, sizeof(p2), "%s/%s", fdDir, fe->d_name);
            char t2[256]; ssize_t m = readlink(p2, t2, sizeof(t2) - 1);
            if (m <= 0) continue;
            t2[m] = 0;
            if (strcmp(t2, target) == 0) {
                char st[64]; snprintf(st, sizeof(st), "/proc/%s/status", de->d_name);
                FILE* f = fopen(st, "r");
                if (f) {
                    char line[128];
                    while (fgets(line, sizeof(line), f)) {
                        unsigned int u = 0;
                        if (sscanf(line, "Uid:%u", &u) == 1) { found = static_cast<uid_t>(u); break; }
                    }
                    fclose(f);
                }
                break;
            }
        }
        closedir(fds);
        if (found) break;
    }
    closedir(proc);
    return found;
}

static uid_t currentCallerUid() {
    if (!threadSelf || !getCallingUid) return 0;
    void* self = threadSelf();
    return self ? static_cast<uid_t>(getCallingUid(self)) : 0;
}
static bool installed, enabled, emitted;
static wander::StepClock stepClock;
static uint64_t rawCounter, counter, counterOffset, packets;
static uint64_t generatedSteps, sentEvents, retryWrites, writeErrors, droppedEvents;

static int64_t bootNanos() {
    timespec t{}; clock_gettime(CLOCK_BOOTTIME, &t);
    return int64_t(t.tv_sec) * 1000000000LL + t.tv_nsec;
}

// Non-trivial return value matches Android sp<BitTube>'s indirect-return ABI.
struct Strong {
    void* ptr = nullptr;
    Strong() = default;
    Strong(const Strong&) = delete;
    ~Strong() { if (ptr && decStrong) decStrong(ptr, this); }
};
using GetChannel = Strong (*)(const void*);

// Read symbols from already loaded ELF objects. This avoids private-library
// dlopen restrictions in an injected module's Android linker namespace.
static void* loadedSymbol(const char* library, const char* name) {
    FILE* maps = fopen("/proc/self/maps", "re");
    if (!maps) return nullptr;
    char line[1024]; uintptr_t base = 0;
    std::string suffix = std::string("/") + library;
    while (fgets(line, sizeof(line), maps)) {
        unsigned long start, end, offset; char perms[8];
        if (strstr(line, suffix.c_str()) && sscanf(line, "%lx-%lx %7s %lx", &start, &end, perms, &offset) == 4
                && offset == 0 && perms[0] == 'r') { base = start; break; }
    }
    fclose(maps);
    if (!base) return nullptr;
    const auto* eh = reinterpret_cast<const Elf64_Ehdr*>(base);
    if (memcmp(eh->e_ident, ELFMAG, SELFMAG) || eh->e_ident[EI_CLASS] != ELFCLASS64) return nullptr;
    const auto* ph = reinterpret_cast<const Elf64_Phdr*>(base + eh->e_phoff);
    const Elf64_Dyn* dynamic = nullptr;
    for (int i=0; i<eh->e_phnum; i++) if (ph[i].p_type == PT_DYNAMIC) dynamic = reinterpret_cast<const Elf64_Dyn*>(base + ph[i].p_vaddr);
    if (!dynamic) return nullptr;
    const Elf64_Sym* symbols = nullptr; const char* strings = nullptr;
    const uint32_t *hash = nullptr, *gnu = nullptr; size_t stringSize = 0;
    auto pointer = [base](uintptr_t p) { return p < base ? p + base : p; };
    for (const auto* d=dynamic; d->d_tag != DT_NULL; d++) {
        switch (d->d_tag) {
            case DT_SYMTAB: symbols = reinterpret_cast<const Elf64_Sym*>(pointer(d->d_un.d_ptr)); break;
            case DT_STRTAB: strings = reinterpret_cast<const char*>(pointer(d->d_un.d_ptr)); break;
            case DT_STRSZ: stringSize = d->d_un.d_val; break;
            case DT_HASH: hash = reinterpret_cast<const uint32_t*>(pointer(d->d_un.d_ptr)); break;
            case DT_GNU_HASH: gnu = reinterpret_cast<const uint32_t*>(pointer(d->d_un.d_ptr)); break;
        }
    }
    if (!symbols || !strings) return nullptr;
    size_t count = hash ? hash[1] : 0;
    if (!count && gnu) {
        uint32_t bucketsCount=gnu[0], first=gnu[1], bloomCount=gnu[2];
        const auto* buckets = reinterpret_cast<const uint32_t*>(reinterpret_cast<const uint64_t*>(gnu + 4) + bloomCount);
        const auto* chains = buckets + bucketsCount;
        uint32_t last = 0; for (uint32_t i=0;i<bucketsCount;i++) last=std::max(last,buckets[i]);
        if (last < first) count = first;
        else { count = last; while (count < 100000 && !(chains[count++ - first] & 1)) {} }
    }
    for (size_t i=0;i<count && i<100000;i++) {
        if (symbols[i].st_value && symbols[i].st_name < stringSize && !strcmp(strings + symbols[i].st_name, name))
            return reinterpret_cast<void*>(base + symbols[i].st_value);
    }
    return nullptr;
}

static int activateHook(void* device, void* ident, int handle, int active) {
    int result = originalActivate(device, ident, handle, active);
    if (result != 0) return result;
    std::lock_guard<std::mutex> guard(mutex);
    auto type = sensorTypes.find(handle);
    recordCall(static_cast<int>(currentCallerUid()), handle,
               type == sensorTypes.end() ? -1 : type->second, active);
    if (type == sensorTypes.end()) return result;
    if (!active) {
        auto c = channels.find(ident);
        if (c != channels.end()) {
            c->second.handles.erase(handle);
            // Do not deliver buffered events for a sensor that was disabled.
            c->second.pending.eraseIf([handle](const Event& event) { return event.sensor == handle; });
            if (c->second.handles.empty()) { close(c->second.fd); channels.erase(c); }
        }
        return result;
    }
    auto c = channels.find(ident);
    if (c == channels.end()) {
        void** vtable = *reinterpret_cast<void***>(ident);
        Dl_info info{};
        // The primary ISensorEventConnection vtable slot is verified against this
        // device's BnSensorEventConnection::onTransact (GET_SENSOR_CHANNEL case).
        if (!dladdr(vtable[4], &info) || !info.dli_fname
                || !strstr(info.dli_fname, "libsensorservice.so")) return result;
        Strong tube = reinterpret_cast<GetChannel>(vtable[4])(ident);
        if (!tube.ptr) return result;
        int fd = fcntl(getSendFd(tube.ptr), F_DUPFD_CLOEXEC, 0);
        if (fd < 0) return result;
        uid_t owner = currentCallerUid();
        if (owner == 0) owner = uidBySocketFd(fd);
        c = channels.emplace(ident, Channel{fd, {}, {}, owner, 0, ++channelSeq}).first;
    }
    c->second.handles[handle] = type->second;
    return result;
}

static ssize_t writeHook(void* tube, const void* data, size_t bytes) {
    if (!data || bytes == 0 || bytes % sizeof(Event)) return originalWrite(tube, data, bytes);
    std::vector<Event> filtered;
    bool changed = false;
    {
        std::lock_guard<std::mutex> guard(mutex);
        const auto* events = static_cast<const Event*>(data);
        for (size_t i = 0; i < bytes / sizeof(Event); i++) {
            Event event = events[i];
            auto sensor = sensorTypes.find(event.sensor);
            if (sensor == sensorTypes.end() || event.type != sensor->second) {
                filtered.push_back(event); continue;
            }
            // 加速度只做「叠加波形」，真实数据照常放行，避免影响指南针/相机等
            if (event.type == 1 || event.type == 9 || event.type == 10) { filtered.push_back(event); continue; }
            if (event.type == 19) {
                rawCounter = event.value.stepCounter;
                if (!emitted) counter = std::max(counter, rawCounter);
                if (!enabled) {
                    counterOffset = std::max(counterOffset, counter > rawCounter ? counter - rawCounter : 0);
                    event.value.stepCounter = rawCounter + counterOffset;
                    counter = std::max(counter, event.value.stepCounter);
                    changed |= counterOffset != 0;
                }
            }
            if (enabled) { changed = true; continue; }
            filtered.push_back(event);
        }
    }
    if (!changed) return originalWrite(tube, data, bytes);
    if (!filtered.empty()) {
        ssize_t sent = originalWrite(tube, filtered.data(), filtered.size() * sizeof(Event));
        if (sent < 0) return sent;
    }
    return static_cast<ssize_t>(bytes);
}

static std::string install(const std::vector<int>& handles, const std::vector<int>& types) {
    std::lock_guard<std::mutex> guard(mutex);
    if (installed) return "ready";
    size_t count = handles.size();
    if (!count || count != types.size()) return "non-wakeup step sensors unavailable";
    void* activate = loadedSymbol("libsensorservice.so", "_ZN7android12SensorDevice8activateEPvii");
    void* write = loadedSymbol("libsensor.so", "_ZN7android7BitTube5writeEPKvm");
    getSendFd = reinterpret_cast<GetFd>(loadedSymbol("libsensor.so", "_ZNK7android7BitTube9getSendFdEv"));
    decStrong = reinterpret_cast<DecStrong>(loadedSymbol("libutils.so", "_ZNK7android7RefBase9decStrongEPKv"));
    threadSelf = reinterpret_cast<ThreadSelf>(loadedSymbol("libbinder.so", "_ZN7android14IPCThreadState4selfEv"));
    getCallingUid = reinterpret_cast<GetCallingUid>(loadedSymbol("libbinder.so", "_ZNK7android14IPCThreadState13getCallingUidEv"));
    auto* transact = static_cast<uint32_t*>(loadedSymbol("libsensor.so",
            "_ZN7android23BnSensorEventConnection10onTransactEjRKNS_6ParcelEPS1_j"));
    bool verified = false;
    if (transact) for (int i = 0; i < 192; i++) {
        // LDR X9,[X8,#0x20], followed soon by BLR X9: stable sp return call site.
        if (transact[i] == 0xf9401109u) {
            for (int j = 1; j <= 3; j++) if (transact[i+j] == 0xd63f0120u) verified = true;
        }
    }
    if (!activate || !write || !getSendFd || !decStrong || !verified)
        return "unsupported native ABI; no hooks installed";
    for (int i = 0; i < count; i++) {
        sensorTypes[handles[i]] = types[i];
        if (types[i] == 19 && (canonicalStepHandle < 0 || handles[i] < canonicalStepHandle))
            canonicalStepHandle = handles[i];
    }
    if (DobbyHook(write, reinterpret_cast<dobby_dummy_func_t>(writeHook), reinterpret_cast<dobby_dummy_func_t*>(&originalWrite)) != 0)
        return "BitTube hook failed";
    if (DobbyHook(activate, reinterpret_cast<dobby_dummy_func_t>(activateHook), reinterpret_cast<dobby_dummy_func_t*>(&originalActivate)) != 0) {
        DobbyDestroy(write); return "SensorDevice hook failed";
    }
    installed = true;
    __android_log_print(ANDROID_LOG_INFO, "WanderNative", "SensorService global native hooks ready (%zu sensors)", count);
    return "ready";
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_wandertrace_xposed_NativeSensors_nativeInstall(JNIEnv* env, jclass, jintArray h, jintArray t) {
    int n=env->GetArrayLength(h);
    if (n != env->GetArrayLength(t)) return env->NewStringUTF("invalid handles");
    std::vector<int> handles(n),types(n);
    env->GetIntArrayRegion(h,0,n,handles.data()); env->GetIntArrayRegion(t,0,n,types.data());
    return env->NewStringUTF(install(handles,types).c_str());
}

// 白名单：/data/misc/wandertrace/whitelist.txt，每行一个 uid。
// 文件存在且非空时，只给这些 uid 下发步频/波形；不存在则维持「全系统」行为。
static std::set<uid_t> stepWhitelist;
static int64_t whitelistChecked = 0;

static void refreshWhitelist(int64_t now) {
    if (now - whitelistChecked < 2000000000LL) return;
    whitelistChecked = now;
    stepWhitelist.clear();
    FILE* file = fopen("/data/misc/wandertrace/whitelist.txt", "re");
    if (!file) return;
    char line[64];
    while (fgets(line, sizeof(line), file)) {
        long uid = strtol(line, nullptr, 10);
        if (uid > 0) stepWhitelist.insert(static_cast<uid_t>(uid));
    }
    fclose(file);
}

static bool uidAllowed(uid_t uid) {
    if (uid == 0) return true;
    if (stepWhitelist.empty()) return true;
    return stepWhitelist.count(uid) > 0;
}

// 运行时调参文件：/data/misc/wandertrace/override.txt
//   cadence=120          固定步频（跳过抖动），用于定位 App 到底读的是哪路数据
//   accelall=1           加速度波形喂给所有 uid（含 OEM 计步服务），定位是否走系统步数
static double overrideCadence = 0;
static bool overrideAccelAll = false;
static int64_t overrideChecked = 0;

static void refreshOverride(int64_t now) {
    if (now - overrideChecked < 2000000000LL) return;
    overrideChecked = now;
    overrideCadence = 0;
    overrideAccelAll = false;
    FILE* file = fopen("/data/misc/wandertrace/override.txt", "re");
    if (!file) return;
    char line[128];
    while (fgets(line, sizeof(line), file)) {
        double value = 0;
        if (sscanf(line, "cadence=%lf", &value) == 1 && value > 0) overrideCadence = value;
        int flag = 0;
        if (sscanf(line, "accelall=%d", &flag) == 1 && flag != 0) overrideAccelAll = true;
    }
    fclose(file);
}

static std::string tick(bool active, double target, int64_t session, int64_t now) {
    refreshOverride(now);
    refreshWhitelist(now);
    std::lock_guard<std::mutex> guard(mutex);
    enabled = active;
    // Slow cadence wobble for step targets in the running range (160-200 spm):
    // keeps the reported cadence natural without touching the Java side.
    double effective = target;
    if (target >= 160.0) {
        double t = static_cast<double>(now % 1000000LL) / 1000.0;
        double wobble = std::sin(t * 0.35) * 6.0 + std::sin(t * 0.11 + 1.7) * 4.0;
        effective = target + wobble;
        if (effective < 165.0) effective = 165.0;
        if (effective > 200.0) effective = 200.0;
    }
    if (overrideCadence > 0) effective = overrideCadence;
    auto span = stepClock.advance(now, active, session, effective);
    uint64_t before = counter;
    if (span.count) { counter += span.count; generatedSteps += span.count; emitted = true; }
    size_t handles = 0, pending = 0;
    // 每个 uid 只服务一条连接：同一 App 内部多个 listener 会各开一条连接，
    // 部分 App（支付��计步链）会把它们相加，导致步频成倍放大。
    // 不同 uid（主用户 / 各分身）互不影响，多开照常各自生效。
    // 选谁：优先带 step counter(19)/detector(18) 的那条连接 —— 那才是 App
    // 真正用来计步的连接；同档再比新旧。之前只按「最新」选，App 另外开一条
    // 加速度连接时会把事件喂错连接，表现为步频只剩个位数。
    std::set<uid_t> stepUids;
    for (auto& [ident, ch] : channels)
        for (const auto& entry : ch.handles)
            if (entry.second == 19 || entry.second == 18) { stepUids.insert(ch.uid); break; }
    // 计步(19/18) 与 加速度(1/10) 各自按 uid 只保留一条投递连接。
    // 旧版只给计步做了去重，加速度对所有连接照发：同一 App 开了多条带 accel 的
    // 连接时，每条都收到完整波形，用加速度积分计步的 App 会把份数当成步数倍数
    // （实测出现过 1580 步/分 ≈ 8-9 倍）。分开选 primary 之后，App 仍然拿得到
    // accel（不会退回「步频个位数」），但同一 uid 只喂一条，不再成倍。
    auto hasStepHandle = [](const Channel& ch) {
        for (const auto& entry : ch.handles)
            if (entry.second == 19 || entry.second == 18) return true;
        return false;
    };
    auto hasAccelHandle = [](const Channel& ch) {
        for (const auto& entry : ch.handles)
            if (entry.second == 1 || entry.second == 10) return true;
        return false;
    };
    // 不用 lambda 捕获结构化绑定（C++17 不允许），两个分组各写一遍。
    std::map<uid_t, void*> primaryStep, primaryAccel;
    for (auto& [ident, ch] : channels) {
        if (hasStepHandle(ch)) {
            auto it = primaryStep.find(ch.uid);
            if (it == primaryStep.end()) primaryStep[ch.uid] = ident;
            else {
                const Channel& best = channels[it->second];
                int mine = channelRank(ch), theirs = channelRank(best);
                if (mine > theirs || (mine == theirs && ch.seq > best.seq))
                    primaryStep[ch.uid] = ident;
            }
        }
        if (hasAccelHandle(ch)) {
            auto it = primaryAccel.find(ch.uid);
            if (it == primaryAccel.end()) primaryAccel[ch.uid] = ident;
            else {
                const Channel& best = channels[it->second];
                int mine = channelRank(ch), theirs = channelRank(best);
                if (mine > theirs || (mine == theirs && ch.seq > best.seq))
                    primaryAccel[ch.uid] = ident;
            }
        }
    }
    for (auto c = channels.begin(); c != channels.end();) {
        auto& channel = c->second;
        // 白名单优先，且不能被后面的 primary 判定覆盖掉（旧版会被覆盖成 false）
        bool skipDelivery = !uidAllowed(channel.uid);
        if (!skipDelivery) {
            auto it = primaryStep.find(channel.uid);
            if (it != primaryStep.end() && it->second != c->first) skipDelivery = true;
        }
        bool sendAccel = uidAllowed(channel.uid);
        if (sendAccel) {
            auto it = primaryAccel.find(channel.uid);
            if (it != primaryAccel.end() && it->second != c->first) sendAccel = false;
        }
        if (!active) channel.pending.clear();
        else {
            uint64_t previousDrops = channel.pending.dropped();
            if (span.count && !channel.handles.empty()) {
                // 一条连接里可能同时订阅了 step counter / step detector / 加速度。
                // 真实设备上这三者本来是一起喂的：计数器给步数，加速度给波形。
                // 这里按传感器类型分别构造：
                //   type 19 -> 步数计数器递增
                //   type 18 -> 单步事件
                //   type  1 -> 3Hz 正弦加速度波形（App 自己做峰值计步时也能数出 ~180 步/分）
                // 每种类型仍然只发一份，避免同一连接里多个 step handle 被重复累加。
                int stepHandle = -1, stepType = -1;
                for (const auto& entry : channel.handles)
                    if (entry.second == 19) { stepHandle = entry.first; stepType = 19; break; }
                if (stepHandle < 0)
                    for (const auto& entry : channel.handles)
                        if (entry.second == 18) { stepHandle = entry.first; stepType = 18; break; }
                int accelHandle[4]; int accelType[4]; size_t accelCount = 0;
                for (const auto& entry : channel.handles)
                    if ((entry.second == 1 || entry.second == 10) && accelCount < 1) {
                        accelType[accelCount] = entry.second;
                        accelHandle[accelCount++] = entry.first;
                    }
                // 加速度波形只喂给「同时订阅了计步传感器」的 uid（跑步/计步类 App），
                // 指南针/相机/游戏之类不受影响；同一 uid 的加速度连接不再被去重跳过，
                // 否则 App 自己用加速度算步频时拿到的是静止数据（表现为步频个位数）。
                const bool stepApp = (overrideAccelAll || (channel.uid == 0) || stepUids.count(channel.uid) > 0)
                        && uidAllowed(channel.uid);
                if (skipDelivery) stepHandle = -1;
                if (!stepApp || !sendAccel) accelCount = 0;
                // 不再投递的连接必须清空历史积压：它曾经是 primary 时入队的事件
                // 在 primary 切走之后仍会被无条件 flush 出去，客户端会在十几秒内
                // 一口气收到上千个事件，表现为步频瞬间飙到 2700+（实测 sel=0 的
                // 连接一次 +1192 / +1387，而所有 sel=1 的连接都是 1.00x）。
                if (stepHandle < 0 && accelCount == 0) channel.pending.clear();
                // 每步只合成 1 个加速度采样：客户端按「事件个数」计步时，
                // 每步 N 个采样就是 N 倍步频（实测 3 handle x 5 采样 = 2700 步/分）。
                const int kSamples = 1;
                size_t perStep = (stepHandle >= 0 ? 1 : 0) + accelCount * kSamples;
                if (perStep > 0) {
                    uint64_t keep = std::max<uint64_t>(1, wander::StepDelivery<Event>::capacity);
                    uint64_t keepSteps = std::max<uint64_t>(1, keep / perStep);
                    uint64_t first = span.count > keepSteps ? span.count - keepSteps : 0;
                    if (first) channel.pending.recordDropped(first * perStep);
                    double cadenceNow = std::max(1.0, stepClock.cadence());
                    int64_t fallbackNs = static_cast<int64_t>(6e10 / cadenceNow);
                    channel.lastType = (stepHandle >= 0 ? stepType : 1);
                    for (uint64_t i = first; i < span.count; ++i) {
                        int64_t t1 = span.timestamp(i);
                        int64_t t0 = i > 0 ? span.timestamp(i - 1) : t1 - fallbackNs;
                        if (t0 >= t1) t0 = t1 - fallbackNs;
                        if (stepHandle >= 0) {
                            Event event{}; event.version = sizeof(Event); event.sensor = stepHandle;
                            event.type = stepType; event.timestamp = t1;
                            if (stepType == 19) event.value.stepCounter = before + i + 1;
                            else event.value.data[0] = 1;
                            channel.pending.push(event);
                        }
                        for (size_t a = 0; a < accelCount; ++a) {
                            for (int s = 1; s <= kSamples; ++s) {
                                Event sample{}; sample.version = sizeof(Event);
                                sample.sensor = accelHandle[a]; sample.type = accelType[a];
                                sample.timestamp = t0 + (t1 - t0) * s / kSamples;
                                double phase = 6.283185307179586 * static_cast<double>(s) / kSamples;
                                double gravity = accelType[a] == 1 ? 9.81 : 0.0;
                                sample.value.data[0] = static_cast<float>(0.32 * std::sin(phase));
                                sample.value.data[1] = static_cast<float>(0.16 * std::cos(phase));
                                sample.value.data[2] = static_cast<float>(gravity + 2.4 * std::sin(phase));
                                channel.pending.push(sample);
                            }
                        }
                    }
                }
            }
            droppedEvents += channel.pending.dropped() - previousDrops;
            auto result = channel.pending.flush([&](const Event& event) {
                // One event per packet also works with a one-event consumer.
                ssize_t sent = send(channel.fd, &event, sizeof(event), MSG_DONTWAIT | MSG_NOSIGNAL);
                if (sent == static_cast<ssize_t>(sizeof(event))) { ++packets; ++sentEvents; ++channel.sent; return wander::SendResult::Sent; }
                if (sent < 0 && (errno == EPIPE || errno == ECONNRESET || errno == EBADF || errno == ENOTCONN))
                    return wander::SendResult::Closed;
                if (sent < 0 && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR)) {
                    ++retryWrites; return wander::SendResult::Retry;
                }
                ++writeErrors; return wander::SendResult::Error;
            });
            if (result == wander::SendResult::Closed) {
                close(channel.fd); c = channels.erase(c); continue;
            }
        }
        handles += channel.handles.size(); pending += channel.pending.size(); ++c;
    }
    std::string connsDetail;
    {
        char item[160];
        bool firstItem = true;
        for (auto& [ident, ch] : channels) {
            int handleTypes = 0, sampleHandle = -1;
            for (const auto& entry : ch.handles) { handleTypes = handleTypes * 100 + entry.second; sampleHandle = entry.first; }
            int queued = 0;
            if (ioctl(ch.fd, FIONREAD, &queued) != 0) queued = -1;
            snprintf(item, sizeof(item), "%s{\"uid\":%u,\"h\":%zu,\"ht\":%d,\"hd\":%d,\"rk\":%d,\"sent\":%llu,\"sel\":%d,\"q\":%d}",
                     firstItem ? "" : ",", static_cast<unsigned>(ch.uid), ch.handles.size(), handleTypes, sampleHandle,
                     channelRank(ch), ch.sent,
                     (primaryStep.count(ch.uid) && primaryStep[ch.uid] == ident) ? 1 : 0, queued);
            connsDetail += item;
            firstItem = false;
        }
    }
    std::string callsDetail;
    {
        char item[96];
        for (int i = 0; i < callTotal; ++i) {
            const SensorCall& call = callLog[i];
            snprintf(item, sizeof(item), "%s{\"u\":%d,\"h\":%d,\"t\":%d,\"a\":%d}",
                     i ? "," : "", call.uid, call.handle, call.type, call.active);
            callsDetail += item;
        }
    }
    char status[8192]; snprintf(status, sizeof(status),
            "{\"stepPipelineRevision\":2,\"channels\":%zu,\"handles\":%zu,\"cadence\":%.2f,\"counter\":%llu,\"packets\":%llu,"
            "\"generatedSteps\":%llu,\"sentEvents\":%llu,\"pendingEvents\":%zu,\"retryWrites\":%llu,"
            "\"writeErrors\":%llu,\"droppedEvents\":%llu,\"handle\":%d,\"coverage\":\"step+accel\",\"calls\":[%s],\"conns\":[%s]}",
            channels.size(), handles, stepClock.cadence(), static_cast<unsigned long long>(counter), static_cast<unsigned long long>(packets),
            static_cast<unsigned long long>(generatedSteps), static_cast<unsigned long long>(sentEvents), pending,
            static_cast<unsigned long long>(retryWrites), static_cast<unsigned long long>(writeErrors), static_cast<unsigned long long>(droppedEvents), canonicalStepHandle, callsDetail.c_str(), connsDetail.c_str());
    return status;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_wandertrace_xposed_NativeSensors_nativeTick(JNIEnv* env, jclass, jboolean active, jdouble target, jlong session) {
    return env->NewStringUTF(tick(active, target, session, bootNanos()).c_str());
}

// The persistent bridge owns this library independently of reloadable Java module generations.
extern "C" JNIEXPORT jstring JNICALL
Java_com_wandertrace_bridge_NativeBridge_nativeInstall(JNIEnv* env, jclass cls, jintArray h, jintArray t) {
    return Java_com_wandertrace_xposed_NativeSensors_nativeInstall(env, cls, h, t);
}
extern "C" JNIEXPORT jstring JNICALL
Java_com_wandertrace_bridge_NativeBridge_nativeTick(JNIEnv* env, jclass cls, jboolean active, jdouble target, jlong session) {
    return Java_com_wandertrace_xposed_NativeSensors_nativeTick(env, cls, active, target, session);
}
