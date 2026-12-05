package com.wandertrace;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

/** 极简中心标记：柔和光晕 + 同色系圆环 + 中心点。 */
public final class MapCenterView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    public MapCenterView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setLayerType(LAYER_TYPE_SOFTWARE, null);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float d = getResources().getDisplayMetrics().density;
        float x = getWidth() / 2f;
        float y = getHeight() / 2f;

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0x123D6FE0);
        canvas.drawCircle(x, y, 10f * d, paint);

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(2f * d);
        paint.setColor(0xE63D6FE0);
        canvas.drawCircle(x, y, 6.5f * d, paint);

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xFF3D6FE0);
        canvas.drawCircle(x, y, 2.4f * d, paint);
    }
}
