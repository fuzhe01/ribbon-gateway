package com.ribbon.gateway.channel.auth

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.ribbon.gateway.core.RLog
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * 阿里云验证码 2.0 票据铸造。
 *
 * 在隐藏 WebView 里加载目标站点的官方 SDK，第一次无痕验证回调故意返回失败逼出滑块，
 * 用合成的触摸轨迹把滑块拖到底，第二次回调产出的 captchaVerifyParam 才被上游接受。
 */
object AliyunCaptchaBridge {

    /** 铸造参数：站点、场景、前缀。 */
    data class Request(
        val origin: String,
        val sceneId: String,
        val prefix: String,
        val region: String = "cn",
        val timeoutMs: Long = 60_000L,
    )

    private const val UA =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36"

    private const val SDK_URL = "https://o.alicdn.com/captcha-frontend/aliyunCaptcha/AliyunCaptcha.js"

    /** 同一时间只跑一个 WebView，避免多账号并发铸造互相干扰。 */
    private val busy = AtomicBoolean(false)

    /** 当前铸造中的 WebView，供拖动使用。 */
    @Volatile
    private var viewRef: WebView? = null

    /**
     * 铸造一张票据，失败返回 null。
     * 必须先有该会话 Cookie，调用方用 [installCookies] 灌入。
     */
    suspend fun mint(ctx: Context, req: Request, cookie: String): String? {
        if (!busy.compareAndSet(false, true)) {
            RLog.w("AliyunCaptcha", "已有铸造在进行，跳过本次")
            return null
        }
        return try {
            runMint(ctx, req, cookie)
        } catch (e: Exception) {
            RLog.e("AliyunCaptcha", "铸造失败", e)
            null
        } finally {
            busy.set(false)
        }
    }

    /** 把整串 cookie 灌进站点，保证隐藏 WebView 里是已登录态。 */
    fun installCookies(origin: String, cookie: String) {
        if (cookie.isEmpty()) return
        val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        runCatching { cm.setAcceptCookie(true) }
        cookie.split(';').forEach { part ->
            val kv = part.trim()
            if (kv.isEmpty()) return@forEach
            runCatching { cm.setCookie(origin, kv) }
        }
        runCatching { cm.flush() }
    }

    private suspend fun runMint(ctx: Context, req: Request, cookie: String): String? =
        suspendCancellableCoroutine { cont ->
            val main = Handler(Looper.getMainLooper())
            val settled = AtomicBoolean(false)
            val holder = arrayOfNulls<WebView>(1)

            fun finish(value: String?) {
                if (!settled.compareAndSet(false, true)) return
                main.post {
                    runCatching {
                        holder[0]?.let {
                            (it.parent as? android.view.ViewGroup)?.removeView(it)
                            it.stopLoading()
                            it.destroy()
                        }
                    }
                    holder[0] = null
                    viewRef = null
                    if (cont.isActive) cont.resume(value)
                }
            }

            installCookies(req.origin, cookie)

            main.post {
                try {
                    val w = WebView(ctx.applicationContext ?: ctx)
                    holder[0] = w
                    viewRef = w
                    w.setBackgroundColor(0)
                    w.visibility = View.VISIBLE
                    @SuppressLint("SetJavaScriptEnabled")
                    val s = w.settings
                    s.javaScriptEnabled = true
                    s.domStorageEnabled = true
                    s.databaseEnabled = true
                    s.loadsImagesAutomatically = true
                    s.useWideViewPort = true
                    s.loadWithOverviewMode = true
                    s.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    s.userAgentString = UA
                    s.cacheMode = WebSettings.LOAD_NO_CACHE
                    val cm = CookieManager.getInstance()
                    cm.setAcceptCookie(true)
                    cm.setAcceptThirdPartyCookies(w, true)

                    w.addJavascriptInterface(Bridge(::finish), "RibbonCaptcha")
                    w.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            // 页面就绪后再注入，避免 SDK 提前挂到旧 document 上
                            view?.evaluateJavascript(setupJs(req), null)
                            view?.evaluateJavascript(loadSdkJs(), null)
                            main.postDelayed({
                                view?.evaluateJavascript(initJs(req), null)
                            }, 1500)
                        }
                    }
                    w.loadUrl(req.origin.trimEnd('/') + "/work?lang=zh")

                    main.postDelayed({
                        if (!settled.get()) {
                            runCatching {
                                val w2 = holder[0] ?: return@postDelayed
                                w2.evaluateJavascript("(function(){return (window.__capErr||'')+'|'+(window.__capStage||'')})()") { v ->
                                    RLog.w("AliyunCaptcha", "超时未拿到票据，页面状态=" + v)
                                }
                            }
                            finish(null)
                        }
                    }, req.timeoutMs)
                } catch (e: Exception) {
                    RLog.e("AliyunCaptcha", "WebView 准备失败", e)
                    finish(null)
                }
            }
        }

    /** 页面侧桥：接收滑块几何位置请求与最终票据。 */
    private class Bridge(private val done: (String?) -> Unit) {

        /** 页面算好滑块位置后回调，由原生派发触摸拖动。 */
        @JavascriptInterface
        fun sliderRect(x: Float, y: Float, endX: Float, y2: Float) {
            drag(x, y, endX, y2)
        }

        /** 滑块通过后的票据。 */
        @JavascriptInterface
        fun captchaParam(param: String) {
            if (param.isBlank() || !param.trimStart().startsWith("{")) {
                done(null)
                return
            }
            done(param)
        }

        @JavascriptInterface
        fun failed(reason: String) {
            RLog.w("AliyunCaptcha", "页面报错: $reason")
            done(null)
        }
    }

    /**
     * 合成拖动：入场点 + 分步缓入缓出 + 纵向抖动，事件时间戳按真实间隔递增。
     * 采样点太少时票据会被服务端判 captcha_invalid。
     */
    private fun drag(hx: Float, hy: Float, endX: Float, y: Float) {
        val target = viewRef ?: run {
            RLog.w("AliyunCaptcha", "拖动时 WebView 已释放")
            return
        }
        val handler = Handler(Looper.getMainLooper())
        val down = SystemClock.uptimeMillis()
        var t = 0L

        fun send(action: Int, x: Float, y2: Float, delay: Long) {
            val at = t
            handler.postDelayed({
                val ev = MotionEvent.obtain(down, down + at, action, x, y2, 0)
                runCatching { target.dispatchTouchEvent(ev) }
                ev.recycle()
            }, delay)
        }

        val steps = 34
        for (i in 1..5) {
            val p = i / 5f
            send(MotionEvent.ACTION_MOVE, hx - 60f + 60f * p, hy - 20f + 20f * p, t)
            t += 12
        }
        send(MotionEvent.ACTION_DOWN, hx, hy, t)
        t += 120
        var lastX = hx
        for (i in 1..steps) {
            val progress = i.toFloat() / steps
            val tx = hx + (endX - hx) * progress
            val ty = y + if (i < steps) (progress * 2.2).toFloat() else 0f
            for (sub in 1..2) {
                val f = sub / 2f
                send(MotionEvent.ACTION_MOVE, lastX + (tx - lastX) * f,
                    hy + (ty - hy) * f, t)
                t += 9
            }
            lastX = tx
        }
        send(MotionEvent.ACTION_UP, lastX, y, t + 120)
    }

    /** 页面侧：建容器、配置 SDK、初始化并回调滑块位置。 */
    private fun setupJs(req: Request): String = """
        (function(){
          try {
            window.__capErr=''; window.__capStage='setup'; window.__capCalls=0;
            var old=document.getElementById('ribbonCap'); if(old) old.remove();
            var btn=document.createElement('button');
            btn.id='ribbonCapBtn'; btn.textContent='claim';
            btn.style.cssText='position:fixed;left:12px;top:12px;z-index:2147483647;width:120px;height:40px;background:#e33;color:#fff;border:0';
            document.body.appendChild(btn);
            var host=document.createElement('div');
            host.id='ribbonCap'; host.style.cssText='position:fixed;left:12px;top:60px;z-index:2147483647';
            document.body.appendChild(host);
            window.AliyunCaptchaConfig={region:'${req.region}', prefix:'${req.prefix}'};
            return 'ok';
          } catch(e){ if(window.RibbonCaptcha) RibbonCaptcha.failed('setup:'+e); return 'err'; }
        })()
    """.trimIndent()

    private fun loadSdkJs(): String = """
        (function(){
          try {
            if(window.__sdkLoading) return 'skip';
            window.__sdkLoading=true;
            var s=document.createElement('script');
            s.src='$SDK_URL';
            s.onload=function(){ window.__sdkReady=true; };
            s.onerror=function(){ if(window.RibbonCaptcha) RibbonCaptcha.failed('sdk_load'); };
            document.head.appendChild(s);
            return 'ok';
          } catch(e){ return 'err'; }
        })()
    """.trimIndent()

    private fun initJs(req: Request): String = """
        (function(){
          try {
            if(!window.initAliyunCaptcha) return 'no-sdk';
            window.__capStage='init';
            window.initAliyunCaptcha({
              SceneId:'${req.sceneId}', mode:'popup', element:'#ribbonCap',
              button:'#ribbonCapBtn', language:'cn',
              slideStyle:{width:320,height:40},
              captchaVerifyCallback:function(param){
                window.__capCalls++;
                if(window.__capCalls===1){ return Promise.resolve({captchaResult:false,bizResult:false}); }
                window.__param=param;
                try { if(window.RibbonCaptcha) RibbonCaptcha.captchaParam(param); } catch(e){}
                return Promise.resolve({captchaResult:true,bizResult:true});
              },
              onBizResultCallback:function(){},
              onError:function(e){ window.__capErr=String(e); },
              onClose:function(){}
            });
            window.__capStage='click';
            var b=document.getElementById('ribbonCapBtn');
            if(b){ b.click(); window.__capStage='clicked'; }
            setTimeout(function(){
              try {
                var el=document.getElementById('aliyunCaptcha-sliding-slider');
                var body=document.getElementById('aliyunCaptcha-sliding-body');
                if(!el||!body){ window.__capStage='no-slider'; return; }
                var r=el.getBoundingClientRect(), bd=body.getBoundingClientRect();
                window.__capStage='dragging';
                if(window.RibbonCaptcha) RibbonCaptcha.sliderRect(r.x+r.width/2, r.y+r.height/2, bd.x+bd.width-3, bd.y+bd.height/2);
              } catch(e){ window.__capErr='slider:'+e; }
            }, 2500);
            return 'ok';
          } catch(e){ if(window.RibbonCaptcha) RibbonCaptcha.failed('init:'+e); return 'err'; }
        })()
    """.trimIndent()
}
