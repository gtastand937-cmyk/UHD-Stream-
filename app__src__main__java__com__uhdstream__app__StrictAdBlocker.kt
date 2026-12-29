package com.uhdstream.app

import android.content.Context
import android.net.Uri
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * "Strict" ad / tracker / pop-up blocker for the provider websites that open inside the app
 * (Downloads > provider). Modelled on Brave Shields in Aggressive mode:
 *
 *  1. Network layer   - every sub-resource (script, iframe, image, XHR ...) whose host is in the bundled
 *                       EasyList/EasyPrivacy host list (assets/adblock_hosts.txt) is answered with an empty response.
 *  2. Path rules      - third-party requests whose URL looks like an ad / pop-under script are blocked too.
 *  3. Navigation layer- main-frame navigations to ad hosts (pop-unders, redirects) and to non-web schemes
 *                       (intent://, market:// ... "open Play Store" tricks) are cancelled.
 *  4. Pop-ups         - handled in MainActivity.onCreateWindow (no pop-up without a user tap, none to ad hosts).
 *  5. In-page shield  - SHIELD_JS: stubs window.open without a user gesture, hides ad slots and removes the invisible
 *                       full-screen "click-jack" overlays that make the first tap open an ad.
 *
 * It only filters while an EXTERNAL website is showing. The app's own pages (file:///android_asset/...) and the
 * app's own network calls (TMDB, providers, jsDelivr ...) are never touched.
 */
object StrictAdBlocker {
    private const val PREFS = "shields"
    private const val KEY = "strict_adblock"

    /** Block JS redirects to another site that happen without a tap. Off by default: some download
     *  "please wait 5 seconds" pages legitimately redirect to the file host on a timer. */
    private const val BLOCK_UNGESTURED_CROSS_SITE_REDIRECTS = false

    /** Refuse third-party cookies while a website is showing (Brave "block cross-site cookies"). */
    const val BLOCK_THIRD_PARTY_COOKIES = true

    @Volatile var enabled = true
        private set

    @Volatile private var loadedHosts: Set<String>? = null   // full list once assets/adblock_hosts.txt is read
    @Volatile private var pageHost: String = ""          // "" = the app's own page is showing
    private val blocked = AtomicInteger(0)

    val blockedCount: Int get() = blocked.get()

    fun init(ctx: Context) {
        enabled = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, true)
        // ~50k hosts: load off the main thread; BUILTIN_HOSTS protects us until it is ready.
        thread(name = "adblock-load") {
            try {
                val set = HashSet<String>(70_000)
                set.addAll(BUILTIN_HOSTS)
                ctx.assets.open("adblock_hosts.txt").bufferedReader().useLines { lines ->
                    for (raw in lines) {
                        val l = raw.trim()
                        if (l.isEmpty() || l[0] == '#') continue
                        set.add(l.lowercase())
                    }
                }
                loadedHosts = set
            } catch (_: Exception) {
                // keep BUILTIN_HOSTS
            }
        }
    }

    fun setEnabled(ctx: Context, on: Boolean) {
        enabled = on
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply()
    }

    // ------------------------------------------------------------------ page state

    /** Call for every main-frame page start. */
    fun onPageStarted(url: String?) {
        val u = url ?: return
        val host = if (u.startsWith("http://", true) || u.startsWith("https://", true))
            (Uri.parse(u).host ?: "").lowercase() else ""
        if (host != pageHost) blocked.set(0)
        pageHost = host
    }

    /** True while an external website (not the app's own page) is showing. */
    fun siteMode(): Boolean = enabled && pageHost.isNotEmpty()

    // ------------------------------------------------------------------ decisions

    /** Sub-resource request (script / iframe / image / xhr ...). */
    fun shouldBlockRequest(uri: Uri): Boolean {
        if (!enabled) return false
        val page = pageHost
        if (page.isEmpty()) return false                       // app page: never filter
        val scheme = uri.scheme ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = (uri.host ?: return false).lowercase()
        val thirdParty = site(host) != site(page)
        if (!thirdParty) return false                          // the site's own files are never blocked
        if (isBlockedHost(host) || PATH_RULES.containsMatchIn(
                (uri.encodedPath ?: "").lowercase() + "?" + (uri.encodedQuery ?: "").lowercase())
        ) {
            blocked.incrementAndGet()
            return true
        }
        return false
    }

    /** Main-frame navigation (link tap, JS redirect, server redirect). true = cancel it. */
    fun shouldBlockNavigation(uri: Uri, hasGesture: Boolean, isRedirect: Boolean): Boolean {
        if (!enabled) return false
        val scheme = (uri.scheme ?: "").lowercase()
        val onSite = pageHost.isNotEmpty()
        if (scheme != "http" && scheme != "https") {
            // intent://, market://, tel:, custom app schemes ... only a nuisance coming from a website
            return onSite && scheme !in SAFE_SCHEMES
        }
        val host = (uri.host ?: return false).lowercase()
        if (isBlockedHost(host)) { blocked.incrementAndGet(); return true }
        if (BLOCK_UNGESTURED_CROSS_SITE_REDIRECTS && onSite && !hasGesture && !isRedirect && site(host) != site(pageHost)) {
            blocked.incrementAndGet()
            return true
        }
        return false
    }

    /** A pop-up / target=_blank wants to open [url]. Only plain, non-ad web pages are allowed. */
    fun allowPopupNavigation(url: String): Boolean {
        if (!enabled) return url.startsWith("http", true)
        val u = Uri.parse(url)
        val scheme = (u.scheme ?: "").lowercase()
        if (scheme != "http" && scheme != "https") return false
        val host = (u.host ?: return false).lowercase()
        if (isBlockedHost(host)) { blocked.incrementAndGet(); return false }
        return true
    }

    // ------------------------------------------------------------------ helpers

    private fun isBlockedHost(host: String): Boolean {
        val set = loadedHosts ?: BUILTIN_HOSTS
        var h = host
        while (true) {
            if (set.contains(h)) return true
            val i = h.indexOf('.')
            if (i < 0) return false
            h = h.substring(i + 1)
            if (!h.contains('.')) return false               // never test a bare TLD
        }
    }

    private val SECOND_LEVEL = setOf("co", "com", "org", "net", "gov", "edu", "ac", "or", "ne")

    /** Cheap "registrable domain" (example.co.in, example.com ...). */
    private fun site(host: String): String {
        val p = host.split('.')
        if (p.size <= 2) return host
        val last = p[p.size - 1]
        val sld = p[p.size - 2]
        return if (last.length == 2 && sld in SECOND_LEVEL) p.takeLast(3).joinToString(".")
        else p.takeLast(2).joinToString(".")
    }

    /** Third-party URLs that look like ad / pop-under delivery even if the host is unknown. */
    private val PATH_RULES = Regex(
        "(popunder|pop-under|popads|popcash|pop\\.js|/adserver|/ad-server|adsbygoogle|/pagead/|/prebid|" +
            "/ads/|/adv/|/advert|/banner-?ads?/|/vast\\.(xml|php)|/aclk\\b|/adframe|/ad_frame|/showad|/getad|" +
            "/ads?\\.(js|php|html)|/ad\\.(js|php|html))"
    )

    private val SAFE_SCHEMES = setOf("about", "javascript", "data", "blob", "file")

    /** Last-resort list (used until / unless assets/adblock_hosts.txt is loaded). */
    private val BUILTIN_HOSTS: Set<String> = setOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adnxs.com",
        "propellerads.com", "popads.net", "popcash.net", "exoclick.com", "exosrv.com", "exdynsrv.com",
        "juicyads.com", "adsterra.com", "hilltopads.net", "clickadu.com", "trafficjunky.net",
        "onclickads.net", "onclkds.com", "a-ads.com", "adcash.com", "richads.com", "admaven.com",
        "ad-maven.com", "monetag.com", "realsrv.com", "tsyndicate.com", "taboola.com", "outbrain.com",
        "revcontent.com", "mgid.com", "zedo.com", "yllix.com", "bidvertiser.com", "trafficstars.com",
        "popmyads.com", "plugrush.com", "adtng.com", "scorecardresearch.com", "quantserve.com",
        "hotjar.com", "ads-twitter.com", "connect.facebook.net"
    )

    // ------------------------------------------------------------------ in-page shield

    /**
     * Injected at document start into the top frame of every http(s) page (MainActivity.installShield).
     * NOTE: this is a Kotlin raw string - keep the dollar sign out of it.
     */
    val SHIELD_JS: String = """
(function(){
  try{
    if(window.top!==window.self)return;
    var pr=location.protocol; if(pr!=='http:'&&pr!=='https:')return;
    if(window.__uhdShield)return; window.__uhdShield=1;
  }catch(e){return}

  // 1) window.open without a real tap is always an ad -> hand back a dead stub so the script thinks it worked
  function fake(){return{closed:false,focus:function(){},blur:function(){},close:function(){},postMessage:function(){},
    document:{write:function(){},writeln:function(){},open:function(){},close:function(){}},
    location:{href:'',assign:function(){},replace:function(){}}}}
  var realOpen=window.open;
  window.open=function(){
    var active=false;
    try{active=!!(navigator.userActivation&&navigator.userActivation.isActive)}catch(e){}
    if(!active)return fake();
    return realOpen.apply(window,arguments);
  };

  // 2) hide ad slots that the network layer emptied
  var css=[
    'ins.adsbygoogle','.adsbygoogle','[id^="google_ads_iframe"]','[id^="div-gpt-ad"]','[id^="aswift_"]',
    'iframe[src*="doubleclick.net"]','iframe[src*="googlesyndication"]','iframe[src*="adsterra"]',
    'iframe[src*="exoclick"]','iframe[src*="juicyads"]','iframe[src*="popads"]','iframe[src*="propellerads"]',
    'iframe[src*="hilltopads"]','iframe[src*="clickadu"]','iframe[src*="monetag"]',
    '[class*="popunder"]','[id*="popunder"]','div[id^="ad_"]','div[id^="ads_"]','div[class^="ad-"]',
    'div[class^="ads-"]','.ad-slot','.advert','.adverts','.advertisement','[data-ad-slot]','[data-ad-client]'
  ].join(',')+'{display:none!important;visibility:hidden!important;height:0!important;min-height:0!important}';
  function addCss(){
    try{
      if(document.getElementById('__uhd_shield_css'))return;
      var s=document.createElement('style');s.id='__uhd_shield_css';s.textContent=css;
      (document.head||document.documentElement).appendChild(s);
    }catch(e){}
  }
  addCss();
  document.addEventListener('DOMContentLoaded',addCss);

  // 3) remove invisible / empty full-screen overlays (click-jacking: the first tap would open an ad)
  function sweep(){
    try{
      var body=document.body; if(!body)return;
      var vw=window.innerWidth,vh=window.innerHeight;
      var list=[].slice.call(body.children);
      list.forEach(function(el){
        if(!el||el.nodeType!==1||el.id==='__uhd_app_back'||el.id==='__uhd_shield')return;
        var tag=el.tagName;
        if(tag==='SCRIPT'||tag==='STYLE'||tag==='LINK'||tag==='NOSCRIPT')return;
        var cs=getComputedStyle(el);
        if(cs.position!=='fixed'&&cs.position!=='absolute')return;
        var z=parseInt(cs.zIndex,10); if(!(z>=1000))return;
        var r=el.getBoundingClientRect();
        if(r.width<vw*0.8||r.height<vh*0.8)return;
        if(el.querySelector('video,input,textarea,select,form,canvas,'+
          'iframe[src*="cloudflare"],iframe[src*="recaptcha"],iframe[src*="hcaptcha"],iframe[src*="turnstile"]'))return;
        var empty=!(el.innerText||el.textContent||'').trim();
        var clear=parseFloat(cs.opacity)<0.1;
        if(empty||clear)el.remove();
      });
    }catch(e){}
  }
  var timer=null;
  function later(){ if(timer)return; timer=setTimeout(function(){timer=null;sweep()},250); }
  document.addEventListener('DOMContentLoaded',function(){
    sweep();
    try{ new MutationObserver(later).observe(document.documentElement,{childList:true,subtree:true}); }catch(e){}
  });
  window.addEventListener('load',function(){sweep();setTimeout(sweep,1500)});
})();
""".trimIndent()
}
