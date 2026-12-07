package com.douyinclip.mobile.tests;

import android.app.Instrumentation;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.webkit.WebView;
import android.view.View;
import com.douyinclip.mobile.DouyinOnlineActivity;
import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Account-free public-entry diagnostic in a fresh, separate WebView data directory. */
public final class OnlineEntryProbe extends Instrumentation {
    private Bundle arguments;
    private DouyinOnlineActivity activity;
    private WebView web;
    private final java.util.List<String> events = java.util.Collections.synchronizedList(new java.util.ArrayList<String>());
    private final java.util.List<String> touches = new java.util.ArrayList<String>();
    private float lastTouchX = -1, lastTouchY = -1;
    private static String publicPath(String value) {
        if (value == null) return "null";
        android.net.Uri uri = android.net.Uri.parse(value);
        return uri.getScheme() + "://" + uri.getHost() + (uri.getPath() == null ? "" : uri.getPath());
    }
    private void record(String value) { if (events.size() < 40) events.add(value); }
    private void watchNavigation() {
        final android.webkit.WebViewClient original = web.getWebViewClient();
        web.setWebViewClient(new android.webkit.WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
                boolean blocked = original.shouldOverrideUrlLoading(view, request);
                record("navigation main=" + request.isForMainFrame() + " blocked=" + blocked + " " + publicPath(request.getUrl().toString()));
                return blocked;
            }
            @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap icon) { original.onPageStarted(view,url,icon); }
            @Override public void onPageFinished(WebView view, String url) { original.onPageFinished(view,url); }
            @Override public void onReceivedError(WebView view, android.webkit.WebResourceRequest request, android.webkit.WebResourceError error) {
                record("network=" + error.getErrorCode() + " main=" + request.isForMainFrame() + " " + publicPath(request.getUrl().toString()));
                original.onReceivedError(view,request,error);
            }
            @Override public void onReceivedHttpError(WebView view, android.webkit.WebResourceRequest request, android.webkit.WebResourceResponse response) {
                record("http=" + response.getStatusCode() + " main=" + request.isForMainFrame() + " " + publicPath(request.getUrl().toString()));
                original.onReceivedHttpError(view,request,response);
            }
            @Override public void onReceivedSslError(WebView view, android.webkit.SslErrorHandler handler, android.net.http.SslError error) { record("ssl"); original.onReceivedSslError(view,handler,error); }
            @Override public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) { record("renderer gone"); return original.onRenderProcessGone(view,detail); }
        });
        final android.webkit.WebChromeClient chrome = web.getWebChromeClient();
        web.setWebChromeClient(new android.webkit.WebChromeClient() {
            @Override public void onProgressChanged(WebView view, int value) { chrome.onProgressChanged(view,value); }
            @Override public void onPermissionRequest(android.webkit.PermissionRequest request) { chrome.onPermissionRequest(request); }
            @Override public void onShowCustomView(View view, CustomViewCallback callback) { chrome.onShowCustomView(view,callback); }
            @Override public void onHideCustomView() { chrome.onHideCustomView(); }
            @Override public boolean onCreateWindow(WebView view, boolean dialog, boolean gesture, android.os.Message message) {
                record("new window gesture=" + gesture); return chrome.onCreateWindow(view,dialog,gesture,message);
            }
            @Override public boolean onConsoleMessage(android.webkit.ConsoleMessage message) {
                if (message.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR) {
                    String text = message.message().replaceAll("https?://[^\\s\\\"']+", "[url]");
                    record("script " + text.substring(0,Math.min(220,text.length())));
                }
                return true;
            }
        });
    }
    private String js(String script) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<String> result = new AtomicReference<>();
        runOnMainSync(() -> web.evaluateJavascript(script, value -> { result.set(value); done.countDown(); }));
        if (!done.await(10, TimeUnit.SECONDS)) throw new AssertionError("JavaScript timed out");
        return result.get();
    }
    private String snapshot() throws Exception {
        return js("JSON.stringify({url:location.origin+location.pathname,title:document.title,text:document.body.innerText.slice(-2200),videos:Array.from(document.querySelectorAll('video')).map(v=>({paused:v.paused,ready:v.readyState,time:v.currentTime,width:v.videoWidth,height:v.videoHeight,error:v.error?v.error.code:null})),loginVisible:Array.from(document.querySelectorAll('input')).some(e=>{var r=e.getBoundingClientRect();return r.width>0&&r.height>0&&/phone|tel|验证码|手机号/i.test([e.type,e.placeholder,e.name].join(' '));})||/扫码登录|验证码登录|手机号登录|登录即同意/.test(document.body.innerText)})");
    }
    private boolean tap(String selector) throws Exception {
        String coordinates = js("(function(){var p="+selector+";if(!p)return null;var v=window.visualViewport;var e=document.elementFromPoint(p[0],p[1]);return {point:p,innerWidth:innerWidth,dpr:devicePixelRatio,visualWidth:v?v.width:innerWidth,visualHeight:v?v.height:innerHeight,offsetLeft:v?v.offsetLeft:0,offsetTop:v?v.offsetTop:0,scale:v?v.scale:1,hit:e?{tag:e.tagName,text:(e.innerText||e.textContent||'').trim().slice(0,60)}:null};})()");
        if (coordinates == null || "null".equals(coordinates)) return false;
        org.json.JSONObject metrics = new org.json.JSONObject(coordinates);
        org.json.JSONArray point = metrics.getJSONArray("point");
        final float cssX=(float)point.getDouble(0), cssY=(float)point.getDouble(1);
        final float cssWidth=(float)metrics.getDouble("visualWidth"), offsetLeft=(float)metrics.getDouble("offsetLeft"), offsetTop=(float)metrics.getDouble("offsetTop");
        final float[] screen = new float[2];
        final int[] origin = new int[2];
        final float[] nativeMetrics = new float[3];
        runOnMainSync(() -> { web.getLocationOnScreen(origin);nativeMetrics[0]=web.getWidth();nativeMetrics[1]=web.getHeight();nativeMetrics[2]=web.getScale();float scale=web.getWidth()/cssWidth; screen[0]=origin[0]+(cssX-offsetLeft)*scale; screen[1]=origin[1]+(cssY-offsetTop)*scale; });
        metrics.put("nativeWidth",nativeMetrics[0]);metrics.put("nativeHeight",nativeMetrics[1]);metrics.put("nativeScale",nativeMetrics[2]);
        metrics.put("originX",origin[0]);metrics.put("originY",origin[1]);metrics.put("touchX",screen[0]);metrics.put("touchY",screen[1]);
        if(screen[0]<origin[0]||screen[0]>=origin[0]+nativeMetrics[0]||screen[1]<origin[1]||screen[1]>=origin[1]+nativeMetrics[1])throw new AssertionError("Target is outside the visible WebView: "+metrics);
        touches.add(metrics.toString());lastTouchX=screen[0];lastTouchY=screen[1];
        android.graphics.Bitmap raw=getUiAutomation().takeScreenshot();
        if(raw!=null){android.graphics.Bitmap marked=raw.copy(android.graphics.Bitmap.Config.ARGB_8888,true);raw.recycle();android.graphics.Canvas canvas=new android.graphics.Canvas(marked);android.graphics.Paint paint=new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);paint.setColor(android.graphics.Color.RED);paint.setStyle(android.graphics.Paint.Style.STROKE);paint.setStrokeWidth(5);canvas.drawCircle(lastTouchX,lastTouchY,24,paint);canvas.drawLine(lastTouchX-35,lastTouchY,lastTouchX+35,lastTouchY,paint);canvas.drawLine(lastTouchX,lastTouchY-35,lastTouchX,lastTouchY+35,paint);java.io.File file=new java.io.File(getTargetContext().getExternalFilesDir(null),"entry-probe-touch-"+touches.size()+".png");try(java.io.FileOutputStream output=new java.io.FileOutputStream(file)){marked.compress(android.graphics.Bitmap.CompressFormat.PNG,100,output);}finally{marked.recycle();}}
        long now=SystemClock.uptimeMillis();
        android.view.MotionEvent down=android.view.MotionEvent.obtain(now,now,android.view.MotionEvent.ACTION_DOWN,screen[0],screen[1],0);
        android.view.MotionEvent up=android.view.MotionEvent.obtain(now,now+80,android.view.MotionEvent.ACTION_UP,screen[0],screen[1],0);
        try { sendPointerSync(down); sendPointerSync(up); } finally { down.recycle(); up.recycle(); }
        return true;
    }
    private String textTarget(String text) {
        return "(function(){var a=Array.from(document.querySelectorAll('button,a,span,div')).filter(e=>{var r=e.getBoundingClientRect();return e.textContent.trim()==='"+text+"'&&r.width>0&&r.height>0&&r.left>=0&&r.top>=0&&r.right<=innerWidth&&r.bottom<=innerHeight;});a.sort((a,b)=>{var x=a.getBoundingClientRect(),y=b.getBoundingClientRect();return x.width*x.height-y.width*y.height;});if(!a.length)return null;var r=a[0].getBoundingClientRect();return [(r.left+r.right)/2,(r.top+r.bottom)/2,innerWidth];})()";
    }
    private void capture(Bundle result,String name) throws Exception {
        android.graphics.Bitmap image=getUiAutomation().takeScreenshot();
        if(image==null) throw new AssertionError("Screenshot unavailable");
        java.io.File file=new java.io.File(getTargetContext().getExternalFilesDir(null),"entry-probe-"+name+".png");
        try(java.io.FileOutputStream output=new java.io.FileOutputStream(file)){image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,output);}finally{image.recycle();}
        result.putString(name+"Screenshot",file.getAbsolutePath());
    }
    @Override public void onCreate(Bundle args) {
        super.onCreate(args); arguments=args;
        // A unique suffix prevents this diagnostic from opening an existing account session.
        WebView.setDataDirectorySuffix("entry-probe-"+System.currentTimeMillis());
        start();
    }
    @Override public void onStart() {
        Bundle result=new Bundle();
        try {
            activity=(DouyinOnlineActivity)startActivitySync(new Intent(getTargetContext(),DouyinOnlineActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            runOnMainSync(() -> {
                View open=activity.getWindow().getDecorView().findViewWithTag("online_open"); open.performClick();
                try{Field field=DouyinOnlineActivity.class.getDeclaredField("browser");field.setAccessible(true);web=(WebView)field.get(activity);}catch(Exception error){throw new RuntimeException(error);}
                web.stopLoading();watchNavigation();
                String url=arguments.getString("url",DouyinOnlineActivity.HOME);
                if(!DouyinOnlineActivity.isOfficialPage(url))throw new AssertionError("Official HTTPS only");
                web.loadUrl(url);
            });
            SystemClock.sleep(14000);
            result.putString("before",snapshot());
            result.putString("agent",js("JSON.stringify({ua:navigator.userAgent,uaData:navigator.userAgentData?navigator.userAgentData.toJSON():null})"));
            capture(result,"before");
            String action=arguments.getString("action","inspect");
            if("login".equals(action)){
                boolean tapped=tap(textTarget("登录"));
                if(!tapped)tapped=tap(textTarget("我的"));
                result.putBoolean("targetTapped",tapped); SystemClock.sleep(5000);
                if(tapped&&"false".equals(js("Array.from(document.querySelectorAll('input')).some(e=>{var r=e.getBoundingClientRect();return r.width>0&&r.height>0&&/phone|tel|验证码|手机号/i.test([e.type,e.placeholder,e.name].join(' '));})||/扫码登录|验证码登录|手机号登录|登录即同意/.test(document.body.innerText)"))&&tap(textTarget("登录")))SystemClock.sleep(5000);
            }else if("play".equals(action)){
                boolean tapped=tap("(function(){function ok(e){var r=e.getBoundingClientRect();return r.width>90&&r.height>65&&r.top>20&&r.bottom<innerHeight&&r.left>60&&r.right<=innerWidth;}var a=Array.from(document.querySelectorAll('a[href*=\"/video/\"]')).filter(ok);if(!a.length)a=Array.from(document.querySelectorAll('img')).filter(ok);if(!a.length)return null;var r=a[0].getBoundingClientRect();return [(r.left+r.right)/2,(r.top+r.bottom)/2,innerWidth];})()");
                result.putBoolean("targetTapped",tapped); SystemClock.sleep(8000);
            }
            result.putString("after",snapshot());
            String first=js("JSON.stringify(Array.from(document.querySelectorAll('video')).map(v=>({time:v.currentTime,paused:v.paused,ready:v.readyState,width:v.videoWidth,error:v.error?v.error.code:null})))");
            SystemClock.sleep(3500);
            String second=js("JSON.stringify(Array.from(document.querySelectorAll('video')).map(v=>({time:v.currentTime,paused:v.paused,ready:v.readyState,width:v.videoWidth,error:v.error?v.error.code:null})))");
            result.putString("mediaFirst",first);result.putString("mediaSecond",second);
            result.putString("events",events.toString());result.putString("touches",touches.toString());result.putInt("touchCount",touches.size());capture(result,action);
            result.putString("result","DIAGNOSTIC_COMPLETE");
            finish(android.app.Activity.RESULT_OK,result);
        }catch(Throwable error){result.putString("result","FAIL");result.putString("error",error.toString());finish(android.app.Activity.RESULT_CANCELED,result);}
    }
}
