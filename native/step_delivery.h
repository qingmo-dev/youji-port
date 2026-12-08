#pragma once
#include <cstddef>
#include <cstdint>
#include <deque>

namespace wander {
enum class SendResult { Sent, Retry, Closed, Error };

// A bounded per-client queue. Congestion does not silently consume an event;
// overflow drops the oldest event and is explicitly reported to diagnostics.
template<class Event> class StepDelivery {
    std::deque<Event> pending;
    uint64_t droppedCount = 0;
public:
    // 队列上限压到 16：对端读取慢时 send() 返回 EAGAIN，队列会一路积压到上限，
    // 等对端恢复后一次性吐出，客户端在十几秒内收到几百个事件（实测单连接
    // +465 / +537，注入只有 +126）。上限越小，最坏情况下的爆发越可控。
    static constexpr size_t capacity = 16;
    size_t size() const { return pending.size(); }
    uint64_t dropped() const { return droppedCount; }
    void recordDropped(uint64_t count) { droppedCount += count; }
    void clear() { pending.clear(); }
    template<class Predicate> void eraseIf(Predicate predicate) {
        for (auto i = pending.begin(); i != pending.end();) {
            if (predicate(*i)) i = pending.erase(i); else ++i;
        }
    }
    void push(const Event& event) {
        if (pending.size() == capacity) { pending.pop_front(); ++droppedCount; }
        pending.push_back(event);
    }
    template<class Sender> SendResult flush(Sender sender, size_t budget = 64) {
        while (!pending.empty() && budget--) {
            SendResult result = sender(pending.front());
            if (result != SendResult::Sent) return result;
            pending.pop_front();
        }
        return SendResult::Sent;
    }
};
}
