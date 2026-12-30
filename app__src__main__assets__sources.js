// Provider on/off switches, install status and M3U Live TV.
// Loaded after the main script in index.html and uses its helpers ($, esc, D, provCall, play state).

function loadJson(key,fallback){try{const v=JSON.parse(localStorage.getItem(key));return v==null?fallback:v}catch(e){return fallback}}
function saveJson(key,v){try{localStorage.setItem(key,JSON.stringify(v));return true}catch(e){return false}}

const OFF=new Set((loadJson("provOff1",[])||[]));
window.PROVIDER_OFF=OFF;
// providers the manifest flags as broken upstream are listed but start switched off (decided once per provider)
function applyProviderDefaults(){
  const seen=new Set(loadJson("provSeen1",[])||[]);let ch=false;
  PROVS.forEach(p=>{if(!seen.has(p.id)){seen.add(p.id);if(p.upDisabled)OFF.add(p.id);ch=true}});
  if(ch){saveJson("provSeen1",[...seen]);saveJson("provOff1",[...OFF])}
}

// ---- settings ----
const swRow=(attr,id,name,note,on,extra)=>`<div class="set-row"><div class="set-row-text"><b>${esc(name)}</b>${note?`<small>${esc(note)}</small>`:""}</div>${extra||""}<button class="set-switch${on?" on":""}" ${attr}="${esc(id)}" role="switch" aria-checked="${!!on}" aria-label="${esc(name)}"></button></div>`;

function renderProvStat(){
  const el=$("#provStat");if(!el)return;
  const st=(window.VegaHub&&VegaHub.installState&&VegaHub.installState())||{};
  const n=PROVS.length;
  let head,sub;
  if(st.running&&st.total){head="Installing providers…";sub=Math.min(st.done,st.total)+" / "+st.total+" modules cached"}
  else if(st.finished&&!st.failed){head=n+" providers installed";sub="Cached on this device — playback starts instantly"}
  else if(st.finished&&st.failed){head=n+" providers (some modules missing)";sub="Reconnect and reopen the app to finish installing"}
  else{head=n+" providers";sub="Preparing…"}
  el.innerHTML='<div class="set-row-text"><b>'+esc(head)+'</b><small>'+esc(sub)+'</small></div>';
}
function renderDefProvs(){
  const box=$("#defProvBox");if(!box)return;
  const cur=getDefProvs(),opts=PROVS.filter(p=>!OFF.has(p.id)).slice().sort((a,b)=>a.pname.localeCompare(b.pname));
  const rows=[0,1,2,3,4].map(i=>{
    const sel=cur[i]||"";
    const o='<option value="">— none —</option>'+opts.map(p=>`<option value="${esc(p.id)}"${p.id===sel?" selected":""}>${esc(p.pname)}</option>`).join("");
    return `<div class="set-row"><div class="set-row-text"><b>${i+1}${i===0?" · tried first":""}</b></div><select class="def-sel" data-def="${i}">${o}</select></div>`;
  }).join("");
  box.innerHTML='<div class="set-row"><div class="set-row-text"><small>Tried first, in this order, for every title. If none of them has it, the other providers are used automatically.</small></div></div>'+rows+
    '<div class="set-row"><div class="set-row-text"><b>Reset order</b><small>MovieBox · Castle · MovieBox Web · 1Flex · HdHub4u</small></div><button class="def-reset" id="defReset">Reset</button></div>';
}
function provStatus(id){
  if(typeof PROV_OKT!=="undefined"&&PROV_OKT[id])return "✓ worked";
  const e=(typeof PROV_SERR!=="undefined"&&PROV_SERR[id])||(typeof PROV_ERR!=="undefined"&&PROV_ERR[id])||"";
  return e?("⚠ "+String(e).replace(/\s+/g," ").slice(0,70)):"not used yet";
}
const DLOFF=new Set((loadJson("dlProvOff1",[])||[]));
window.DLPROVIDER_OFF=DLOFF;
function renderDlProviders(){
  const box=$("#dlProvSettings");if(!box)return;
  if(!DL_PROVS.length){box.innerHTML='<div class="set-row"><div class="set-row-text"><small>No downloading providers added yet.</small></div></div>';return}
  box.innerHTML=DL_PROVS.map(p=>swRow("data-dlprov",p.id,p.pname,"download",!DLOFF.has(p.id))).join("");
}
const dlSet=$("#dlProvSettings");if(dlSet)dlSet.onclick=e=>{
  const k=e.target.dataset.dlprov;if(!k)return;
  DLOFF.has(k)?DLOFF.delete(k):DLOFF.add(k);
  saveJson("dlProvOff1",[...DLOFF]);renderDlProviders();
};
function renderSources(){
  const list=$("#provList");if(!list)return;
  applyProviderDefaults();
  renderProvStat();
  list.innerHTML=PROVS.map(p=>swRow("data-prov",p.id,p.pname,(p.vtype?p.vtype+" · ":"")+provStatus(p.id),!OFF.has(p.id))).join("");
  renderDefProvs();
  renderDlProviders();
}
window.addEventListener("vega:install",renderProvStat);
const defBox=$("#defProvBox");if(defBox){
  defBox.onchange=e=>{
    if(!e.target.classList.contains("def-sel"))return;
    const vals=[...defBox.querySelectorAll(".def-sel")].map(x=>x.value).filter(Boolean);
    setDefProvs(vals);renderDefProvs();
  };
  defBox.onclick=e=>{if(e.target.id==="defReset"){setDefProvs(DEF_FALLBACK.slice());renderDefProvs()}};
}
const providerList=$("#provList");if(providerList)providerList.onclick=e=>{
  const k=e.target.dataset.prov;if(!k)return;
  OFF.has(k)?OFF.delete(k):OFF.add(k);
  saveJson("provOff1",[...OFF]);window.PROVIDER_OFF=OFF;renderSources();
  // Refresh the catalogue immediately so enabled/disabled providers take effect
  // without requiring an app restart.
  if(typeof reset==="function")reset();
};
// ---- Live TV ----
const MY_URL="https://livetvbytg.lovable.app/api/public/playlist.m3u";
const LIVE_URL="https://raw.githubusercontent.com/Free-TV/IPTV/master/playlist.m3u8";
// Live TV combines two public lists: Free-TV and iptv-org (grouped by country; the adult list is never used).
// MY_URL is first, so its channels replace same-named ones from the public lists.
const LIVE_URLS=[MY_URL,LIVE_URL,"https://iptv-org.github.io/iptv/index.country.m3u"];
const LIVE_CACHE_VERSION=5;
const LIVE_REFRESH_MS=4*60e3;
// Channels added by hand (always listed first, under the region in "group").
const EXTRA_CHANNELS=[
  {name:"Sony MAX",group:"India",logo:"https://commons.wikimedia.org/wiki/Special:FilePath/SONY_MAX_Logo_2022.png",type:"m3u8",headers:{},url:"https://drk6xq0vhn.gpcdn.net/hls/set_max_m4fb8dz2wp6kr9s_720/index.m3u8"}
];
const CATS=["Favourites","All","News","Sports","Movies","Entertainment","Kids","Music","Documentary","Religious","Regional","Other"];
// The list is grouped by country only, so categories are guessed from channel names.
const CAT_RX=[["Sports",/sport|cricket|football|futbol|golf|racing|tennis|league|espn|star sports/i],
  ["News",/news|ndtv|aaj ?tak|abp|republic|india today|india tv|times now|wion|sansad|24\\b|cnn|bbc world|al ?jazeera|france ?24|dw\\b/i],
  ["Movies",/movie|cinema|cine|film|hbo|sony max|star gold|colors cineplex/i],
  ["Kids",/kids|cartoon|nick(elodeon)?|pogo|disney junior|baby tv|hungama/i],
  ["Music",/music|mtv|vh1|9xm|b4u music|zoom tv|mastiii/i],
  ["Documentary",/documentary|discovery|nat(ional)? geo|history|animal planet|travel|science/i],
  ["Religious",/religious|devotional|bhakti|spiritual|temple|church|islam|quran|sanskar|aastha/i],
  ["Entertainment",/entertain|comedy|drama|series|life|colors|zee|sony|star plus|sun tv/i],
  ["Regional",/regional|marathi|bengali|punjabi|gujarati|odia|assamese|kannada|malayalam|tamil|telugu/i]];
const catOf=n=>(CAT_RX.find(x=>x[1].test(n))||["Other"])[0];
// ---- Favourite channels (stored on the device; one list across all regions) ----
const FAVS=new Set(loadJson("liveFavs",[])||[]);
const favKey=c=>(c.group||"")+"|"+nrm(c.name);
const saveFavs=()=>saveJson("liveFavs",[...FAVS]);
let ALL=[],CHANNELS=[],CAT=FAVS.size?"Favourites":"All",SHOW_MAX=200,LOADING=false,LAST_LOADED_AT=0;
let REGION=loadJson("liveRegion","India");
const liveMsg=t=>{$("#liveMsg").textContent=t||""};
const channelAllowed=c=>{const n=c.name+" "+c.group;
  if(guardVerdict({title:c.name,group:c.group,logo:c.logo})===2)return false;
  return !STRICT||!/\b(18\+|adults?)(?![a-z0-9])/i.test(n)};

$("#setPanel h2").insertAdjacentHTML("afterend",'<div class="set-group"><div class="set-title">Live TV</div><div class="cardbox"><div class="set-row"><div class="set-row-text"><b>Region</b></div><select id="liveRegion" aria-label="Live TV region"></select></div></div></div>');
function fillRegions(){
  const all=[...new Set([REGION,...ALL.map(c=>c.group).filter(Boolean)])].sort((a,b)=>a==="India"?-1:b==="India"?1:a.localeCompare(b));
  $("#liveRegion").innerHTML=all.map(g=>`<option${g===REGION?" selected":""}>${esc(g)}</option>`).join("");
}
$("#liveRegion").onchange=e=>{REGION=e.target.value;saveJson("liveRegion",REGION);SHOW_MAX=200;renderChannels()};

// Saved channel list, so Live TV opens immediately; refresh and validate availability every 4 minutes.
const liveDb=(mode,fn)=>new Promise(res=>{try{const o=indexedDB.open("uhdLive",1);
  o.onupgradeneeded=()=>o.result.createObjectStore("k");o.onerror=()=>res(null);
  o.onsuccess=()=>{const t=o.result.transaction("k",mode),r=fn(t.objectStore("k"));
    t.oncomplete=()=>{o.result.close();res(r.result)};t.onabort=t.onerror=()=>res(null)}}catch(e){res(null)}});
async function loadChannels(){
  if(LOADING)return;
  if(ALL.length&&Date.now()-LAST_LOADED_AT<LIVE_REFRESH_MS)return;
  LOADING=true;
  let savedList=[];
  if(!ALL.length){
    const saved=await liveDb("readonly",x=>x.get("all"));
    if(saved&&Array.isArray(saved.list)&&saved.list.length){
      savedList=saved.list.filter(c=>c&&c.url&&channelAllowed(c));
      // Only version-5 entries are known to have passed availability checks.
      // Never briefly expose an older, unverified cache in search/favourites.
      if(saved.version===LIVE_CACHE_VERSION&&Date.now()-saved.at<LIVE_REFRESH_MS){
        ALL=savedList;LAST_LOADED_AT=saved.at;fillRegions();renderChannels();liveMsg("");LOADING=false;return;
      }
    }
    liveMsg("Loading and checking channel availability…");
  }
  try{
    const rs=await Promise.allSettled(LIVE_URLS.map(u=>provCall("loadPlaylist",u,"")));
    const seen=new Set(),mineNames=new Set(),merged=[];let lastErr="";
    const urlKey=c=>String(c.url||"").trim().toLowerCase(),nameKey=c=>(c.group||"")+"|"+nrm(c.name);
    const add=(c,mine)=>{
      if(!c||!c.name||!c.url||!channelAllowed(c))return;
      const k1=urlKey(c),k2=nameKey(c);
      if(seen.has(k1))return;
      if(!mine&&(seen.has(k2)||mineNames.has(nrm(c.name))))return;
      seen.add(k1);seen.add(k2);
      if(mine){c.mine=true;mineNames.add(nrm(c.name))}
      merged.push(c);
    };
    rs.forEach((x,i)=>{
      if(x.status!=="fulfilled"||!x.value||!x.value.ok){lastErr=lastErr||(x.status==="fulfilled"?String(x.value&&x.value.error||"failed"):String(x.reason&&x.reason.message||x.reason));return}
      for(const c of x.value.channels||[])add(c,i===0);
    });
    for(const c of EXTRA_CHANNELS)add(c,false);
    // If a playlist endpoint is temporarily down, recheck the last known channels;
    // never blindly append cached channels to the visible list.
    if(lastErr)for(const c of savedList.length?savedList:ALL)add(c,!!c.mine);
    if(!merged.length)throw new Error(lastErr||"no channels found");
    liveMsg("Checking channel availability…");
    const checked=await provCall("checkLiveChannels",JSON.stringify(merged));
    if(!checked||!checked.ok)throw new Error(checked&&checked.error||"Channel availability check failed");
    const working=(Array.isArray(checked.channels)?checked.channels:[]).filter(c=>c&&c.url&&channelAllowed(c));
    ALL=working;
    LAST_LOADED_AT=lastErr?0:Date.now();
    // Persist only verified channels. This ensures search, categories and the
    // favourites picker can never load an unverified channel from IndexedDB.
    await liveDb("readwrite",x=>x.put({version:LIVE_CACHE_VERSION,at:Date.now(),list:working},"all"));
    if(!working.length)liveMsg("No working channels are available right now.");
    else liveMsg("");
    fillRegions();renderChannels();
  }catch(e){
    // If playlist fetching fails, recheck the previous list before showing it.
    // A stale channel must not survive merely because its playlist source is down.
    const fallback=ALL.length?ALL:savedList;
    if(fallback.length){
      try{
        const checked=await provCall("checkLiveChannels",JSON.stringify(fallback));
        ALL=checked&&checked.ok&&Array.isArray(checked.channels)?checked.channels.filter(channelAllowed):[];
        LAST_LOADED_AT=0;
        await liveDb("readwrite",x=>x.put({version:LIVE_CACHE_VERSION,at:Date.now(),list:ALL},"all"));
      }catch(_){ALL=[]}
    }else ALL=[];
    fillRegions();renderChannels();
    liveMsg(ALL.length?"Some channel sources could not refresh; showing channels that passed the availability check.":"Couldn't verify channels: "+e.message);
  }
  LOADING=false;
}
function openLive(){fillRegions();renderChannels();loadChannels()}
function renderChannels(){
  $("#catTabs").innerHTML=CATS.map(c=>`<button class="sn${c===CAT?" on":""}" data-cat="${c}">${c==="Favourites"?"★ Favourites":c}</button>`).join("");
  $("#liveFilters").hidden=!ALL.length;
  const q=$("#chQ").value.trim().toLowerCase(),isFav=CAT==="Favourites";
  const matchesQuery=c=>!q||(c.name+" "+(c.group||"")+" "+catOf(c.name+" "+(c.group||""))).toLowerCase().includes(q);
  CHANNELS=isFav
    ?ALL.filter(c=>FAVS.has(favKey(c))&&matchesQuery(c)&&channelAllowed(c))
    :ALL.filter(c=>(c.mine||c.group===REGION)&&(CAT==="All"||catOf(c.name+" "+(c.group||""))===CAT)&&matchesQuery(c)&&channelAllowed(c));
  const fb=$("#favBar");
  fb.hidden=!isFav;
  if(isFav)fb.innerHTML=`<button class="set-save" id="favEdit">${FAVS.size?"Edit favourites ("+FAVS.size+")":"Choose favourite channels"}</button>`;
  const row=(c,i)=>`<button class="ch" data-i="${i}">${/^https?:/i.test(c.logo)?`<img loading="lazy" src="${esc(c.logo)}" alt="" onerror="this.remove()">`:""}<span>${esc(c.name)}${isFav?`<small>${esc(c.group||"")}</small>`:""}</span></button>`;
  $("#chList").innerHTML=CHANNELS.slice(0,SHOW_MAX).map(row).join("")||(isFav
    ?'<div class="msg">'+(FAVS.size?(ALL.length?"No favourite channels match.":""):"No favourite channels yet.<br>Tap “Choose favourite channels” to pick yours.")+'</div>'
    :(ALL.length?'<div class="msg">No channels here.</div>':""));
  $("#chMore").hidden=CHANNELS.length<=SHOW_MAX;
}
// ---- Favourite channel chooser ----
$("#catTabs").insertAdjacentHTML("afterend",'<div id="favBar" hidden></div>');
document.head.insertAdjacentHTML("beforeend",`<style>
#favBar{margin:0 0 12px}
#favModal{position:fixed;inset:0;z-index:99000;background:#0b0b0b;display:flex;flex-direction:column;color:var(--tx,#f2f2f2)}
#favModal[hidden]{display:none!important}
#favModal .fv-head{display:flex;align-items:center;gap:14px;padding:calc(env(safe-area-inset-top) + 14px) 20px 10px}
#favModal .fv-t{flex:1;min-width:0}#favModal .fv-t b{display:block;font-size:17px}
#favModal .fv-t small{color:var(--mu,#b5b5b5);font-size:12.5px}
#favModal .fv-done{padding:11px 26px;border-radius:999px;border:0;background:var(--ac,#ffffff);color:#0e0e0e;font-weight:800;font-size:14px}
#favModal .fv-tools{display:flex;gap:10px;padding:4px 20px 10px;flex-wrap:wrap}
#favModal .fv-tools input,#favModal .fv-tools select{flex:1 1 200px;min-width:0;padding:11px 12px;border-radius:10px;background:#0e0e0e;color:inherit;border:1px solid var(--line,#171717);font-size:14px}
#favList{flex:1;overflow:auto;display:grid;gap:8px;align-content:start;padding:4px 20px 20px;overscroll-behavior:contain}
#favModal .fvrow{display:flex;align-items:center;gap:12px;text-align:left;padding:10px 12px;border-radius:12px;background:#0e0e0e;border:1px solid var(--line,#171717);color:inherit;min-width:0}
#favModal .fvrow img{width:44px;height:44px;object-fit:contain;flex:0 0 44px}
#favModal .fvrow span{flex:1;min-width:0;overflow-wrap:anywhere}
#favModal .fvrow small{display:block;color:var(--mu,#b5b5b5);font-size:11.5px}
#favModal .fvrow i{font-style:normal;font-size:22px;color:#7a7a7a}
#favModal .fvrow.on{border-color:var(--ac,#ffffff);background:#ffffff14}
#favModal .fvrow.on i{color:var(--ac,#ffffff)}
#favModal .fvrow:focus,#favModal .fv-done:focus{outline:3px solid var(--ac,#ffffff);outline-offset:2px}
#favModal .more{margin:0 20px 18px;align-self:flex-start}
#favModal .more[hidden]{display:none!important}
</style>`);
document.body.insertAdjacentHTML("beforeend",`<div id="favModal" hidden role="dialog" aria-modal="true" aria-label="Choose favourite channels">
  <div class="fv-head"><div class="fv-t"><b>Choose favourite channels</b><small id="favCount"></small></div><button id="favDone" class="fv-done">Done</button></div>
  <div class="fv-tools"><input id="favQ" type="search" placeholder="Search channels…"><select id="favReg" aria-label="Region"></select></div>
  <div id="favList"></div><button class="more" id="favMore" hidden>Show more</button></div>`);
let favOpen=false,favMax=200;
const favCount=()=>{$("#favCount").textContent=FAVS.size+" selected · tap a channel to add or remove it"};
function fillFavRegions(){
  const all=[...new Set(ALL.map(c=>c.group).filter(Boolean))].sort((a,b)=>a==="India"?-1:b==="India"?1:a.localeCompare(b));
  $("#favReg").innerHTML='<option value="__all">All regions</option>'+all.map(g=>`<option${g===REGION?" selected":""}>${esc(g)}</option>`).join("");
  if(!all.includes(REGION))$("#favReg").value="__all";
}
function renderFav(){
  const q=$("#favQ").value.trim().toLowerCase(),r=$("#favReg").value;
  const rows=ALL.filter(c=>(r==="__all"||c.group===r)&&((c.name+" "+(c.group||"")+" "+catOf(c.name+" "+(c.group||""))).toLowerCase().includes(q))&&channelAllowed(c));
  $("#favList").innerHTML=rows.slice(0,favMax).map(c=>{
    const k=favKey(c),on=FAVS.has(k);
    return `<button class="fvrow${on?" on":""}" data-k="${esc(k)}" aria-pressed="${on}">${/^https?:/i.test(c.logo)?`<img loading="lazy" src="${esc(c.logo)}" alt="" onerror="this.remove()">`:""}<span>${esc(c.name)}<small>${esc(c.group||"")}</small></span><i>${on?"★":"☆"}</i></button>`}).join("")||'<div class="msg">No channels found.</div>';
  $("#favMore").hidden=rows.length<=favMax;
  favCount();
}
function openFav(){
  if(!ALL.length){liveMsg("Channels are still loading…");loadChannels();return}
  fillFavRegions();favMax=200;$("#favQ").value="";renderFav();
  $("#favModal").hidden=false;favOpen=true;
  try{history.pushState({fav:1},"")}catch(e){}
}
function closeFav(fromPop){
  if(!favOpen)return;
  favOpen=false;$("#favModal").hidden=true;
  if(!fromPop){try{history.back()}catch(e){}}
  renderChannels();
  const b=$("#favEdit");if(b)b.focus({preventScroll:true});
}
window.addEventListener("popstate",()=>{if(favOpen)closeFav(true)});
document.addEventListener("keydown",e=>{if(favOpen&&e.key==="Escape"){e.preventDefault();closeFav()}},true);
$("#favBar").onclick=e=>{if(e.target.closest("#favEdit"))openFav()};
$("#favDone").onclick=()=>closeFav();
$("#favQ").oninput=()=>{favMax=200;renderFav()};
$("#favReg").onchange=()=>{favMax=200;renderFav()};
$("#favMore").onclick=()=>{favMax+=200;renderFav()};
$("#favList").onclick=e=>{
  const b=e.target.closest(".fvrow");if(!b)return;
  const k=b.dataset.k,on=!FAVS.has(k);
  on?FAVS.add(k):FAVS.delete(k);saveFavs();
  b.classList.toggle("on",on);b.setAttribute("aria-pressed",on);b.querySelector("i").textContent=on?"★":"☆";
  favCount();
};
$("#catTabs").onclick=e=>{const c=e.target.dataset.cat;if(c){CAT=c;SHOW_MAX=200;renderChannels()}};
$("#chQ").oninput=()=>{SHOW_MAX=200;renderChannels()};
$("#chMore").onclick=()=>{SHOW_MAX+=200;renderChannels()};
$("#chList").onclick=async e=>{
  const b=e.target.closest(".ch");if(!b)return;
  const c=CHANNELS[b.dataset.i];if(!c)return;
  if(!(window.Android&&Android.playNative)){liveMsg("Playback needs the Android app.");return}
  const embed=/youtube\.com|youtu\.be|twitch\.tv/i.test(c.url);
  let type=c.type;
  if(!type&&!embed){
    liveMsg("Opening "+c.name+"…");
    try{const r=await provCall("streamType",c.url,JSON.stringify(c.headers));if(!r.ok)throw new Error(r.error);type=r.type;liveMsg("")}
    catch(err){liveMsg("Couldn't open "+c.name+": "+err.message);return}
  }
  Android.playNative(JSON.stringify({live:true,embed,title:c.name,baseTitle:c.name,path:"",movie:false,se:0,ep:0,epList:[],dubs:[],dubVers:[],dub:0,
    startPos:0,base:"",sources:[{url:c.url,type,q:0,headers:c.headers,provider:"Live TV",name:c.name,
      drmScheme:c.drmScheme||"",drmLicenseUrl:c.drmLicenseUrl||"",drmHeaders:c.drmHeaders||{}}],subs:[]}));
};
