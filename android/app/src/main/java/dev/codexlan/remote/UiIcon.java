package dev.codexlan.remote;

import android.graphics.*;
import android.graphics.drawable.Drawable;

/** Small vector controls, independent of emoji fonts and screen density. */
final class UiIcon extends Drawable {
    private final String name;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    UiIcon(String name, int color) { this.name = name; paint.setColor(color); paint.setStrokeWidth(1.8f); paint.setStyle(Paint.Style.STROKE); paint.setStrokeCap(Paint.Cap.ROUND); paint.setStrokeJoin(Paint.Join.ROUND); }
    @Override public void draw(Canvas canvas) {
        canvas.save(); canvas.translate(getBounds().left, getBounds().top); canvas.scale(getBounds().width()/24f, getBounds().height()/24f);
        switch (name) {
            case "voice":line(canvas,5,10,5,14);line(canvas,8.5f,6,8.5f,18);line(canvas,12,9,12,15);line(canvas,15.5f,4,15.5f,20);line(canvas,19,10,19,14);break;
            case "plus":line(canvas,12,5,12,19);line(canvas,5,12,19,12);break;
            case "pin":path.reset();path.moveTo(8,3);path.lineTo(16,3);path.lineTo(15,11);path.lineTo(19,15);path.lineTo(5,15);path.lineTo(9,11);path.close();canvas.drawPath(path,paint);line(canvas,12,15,12,22);break;
            case "folder": path.reset();path.moveTo(3,7);path.lineTo(3,5);path.quadTo(3,3,5,3);path.lineTo(10,3);path.lineTo(12,6);path.lineTo(20,6);path.quadTo(22,6,22,8);path.lineTo(20,20);path.lineTo(3,20);path.close();canvas.drawPath(path,paint);line(canvas,3,9,21,9);break;
            case "phone": canvas.drawRoundRect(6,2,18,22,3,3,paint);line(canvas,10,5,14,5);line(canvas,11,19,13,19);break;
            case "desktop": canvas.drawRoundRect(2,3,22,17,2,2,paint);line(canvas,12,17,12,22);line(canvas,7,22,17,22);break;
            case "download": line(canvas,12,3,12,15);line(canvas,7,10,12,15);line(canvas,12,15,17,10);line(canvas,4,16,4,21);line(canvas,4,21,20,21);line(canvas,20,21,20,16);break;
            case "close": line(canvas,6,6,18,18);line(canvas,18,6,6,18);break;
            case "more": for(int i=0;i<3;i++)canvas.drawCircle(5+i*7,12,1,paint);break;
            case "file": path.reset();path.moveTo(7,3);path.lineTo(14,3);path.lineTo(19,8);path.lineTo(19,21);path.lineTo(5,21);path.lineTo(5,3);path.close();canvas.drawPath(path,paint);line(canvas,14,3,14,8);line(canvas,14,8,19,8);line(canvas,8,13,16,13);line(canvas,8,17,14,17);break;
            case "image": canvas.drawRoundRect(3,3,21,21,3,3,paint);canvas.drawCircle(8,8,1.4f,paint);line(canvas,4,18,10,12);line(canvas,10,12,14,16);line(canvas,14,16,17,13);line(canvas,17,13,21,17);break;
            case "scan": line(canvas,4,9,4,4);line(canvas,4,4,9,4);line(canvas,15,4,20,4);line(canvas,20,4,20,9);line(canvas,20,15,20,20);line(canvas,20,20,15,20);line(canvas,9,20,4,20);line(canvas,4,20,4,15);line(canvas,7,12,17,12);break;
            case "bolt-filled": path.reset();path.moveTo(13,3);path.lineTo(5,13);path.lineTo(11,13);path.lineTo(9,21);path.lineTo(19,10);path.lineTo(13,10);path.close();paint.setStyle(Paint.Style.FILL);canvas.drawPath(path,paint);paint.setStyle(Paint.Style.STROKE);break;
            case "search": canvas.drawCircle(10.5f,10.5f,6.5f,paint);line(canvas,15.5f,15.5f,20,20);break;
            case "bolt": line(canvas,13,3,5,13); line(canvas,5,13,11,13); line(canvas,11,13,9,21); line(canvas,9,21,19,10); line(canvas,19,10,13,10); line(canvas,13,10,13,3); break;
            case "reset": canvas.drawArc(4,4,20,20,-145,310,false,paint); line(canvas,4,4,4,10); line(canvas,4,10,10,10); break;
            case "menu": line(canvas,4,7,20,7); line(canvas,4,12,16,12); line(canvas,4,17,20,17); break;
            case "send": line(canvas,12,19,12,5); line(canvas,6,11,12,5); line(canvas,12,5,18,11); break;
            case "stop": canvas.drawRoundRect(6,6,18,18,2,2,paint); break;
            case "back": line(canvas,19,12,5,12); line(canvas,5,12,11,6); line(canvas,5,12,11,18); break;
            case "settings": canvas.drawCircle(12,12,4,paint); canvas.drawCircle(12,12,8,paint); for(int i=0;i<8;i++){double a=i*Math.PI/4; line(canvas,12+(float)Math.cos(a)*8,12+(float)Math.sin(a)*8,12+(float)Math.cos(a)*10,12+(float)Math.sin(a)*10);} break;
            default: line(canvas,9,6,15,12); line(canvas,15,12,9,18);
        }
        canvas.restore();
    }
    private void line(Canvas c,float x,float y,float a,float b){c.drawLine(x,y,a,b,paint);}
    @Override public void setAlpha(int alpha){paint.setAlpha(alpha);invalidateSelf();}
    @Override public void setColorFilter(ColorFilter filter){paint.setColorFilter(filter);}
    @Override public int getOpacity(){return PixelFormat.TRANSLUCENT;}
}
