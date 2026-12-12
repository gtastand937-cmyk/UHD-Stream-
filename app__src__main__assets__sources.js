// User-added sources: provider on/off switches, Stremio add-ons and M3U Live TV.
// Loaded after the main script in index.html and uses its helpers ($, esc, D, provCall, play state).

function loadJson(key,fallback){try{const v=JSON.parse(localStorage.getItem(key));return v==null?fallback:v}catch(e){return fallback}}
function saveJson(key,v){try{localStorage.setItem(key,JSON.stringify(v));return true}catch(e){return false}}

const OFF=new Set((loadJson("provOff1",[])||[]).filter(k=>k!=="moviebox"));
let ADDONS=loadJson("addons1",[]);
const addonKey=a=>"stremio:"+a.url;
function provLabel(k){
  if(k&&String(k).startsWith("vega:")&&window.VegaHub){const vp=VegaHub.getProvider(String(k).slice(5));if(vp)return vp.display_name}
  const p=PROVS.find(x=>x.k===k);if(p)return p.n;
  const a=ADDONS.find(x=>addonKey(x)===k);return a?a.name:k;
}

// ---- Stremio add-ons ----
function addonSearchJobs(term){
  return ADDONS.filter(a=>a.enabled).flatMap(a=>(a.search||[]).slice(0,3).map(c=>
    getFast(`${a.base}/catalog/${encodeURIComponent(c.type)}/${encodeURIComponent(c.id)}/search=${encodeURIComponent(term)}.json`,8000)
      .then(t=>(JSON.parse(t).metas||[]).map(m=>stremioCard(m,"addon",a.base,c.type)))));
}

// Called by renderDet: remember the ids add-ons need for the open title.
function addonContext(it,m){
  const imdb=[m.imdb_id,m.id,it.id].map(String).find(x=>/^tt\d+$/.test(x))||"";
  const videoIds={};
  for(const v of (m.videos||[]))if(v&&v.id)videoIds[Number(v.season)+":"+Number(v.episode||v.number)]=String(v.id);
  D.imdb=imdb;
  D.addonBase=it.source==="addon"?it.baseUrl:"";
  D.addonVideoIds=videoIds;
}

// The id under which an add-on knows the open title, or "" when it can't serve it.
function addonIdFor(a){
  const res=a.stream;
  if(!res||!res.types.includes(D.type))return "";
  const own=D.addonBase===a.base;
  const ids=[own?String(D.id):"",D.imdb].filter(Boolean);
  if(res.idPrefixes.length)return ids.find(id=>res.idPrefixes.some(p=>id.startsWith(p)))||"";
  return ids[0]||"";
}

function addonVersions(){
  if(!D)return [];
  return ADDONS.filter(a=>a.enabled).map(a=>{
    const id=addonIdFor(a);
    return id&&{provider:addonKey(a),pname:a.name,pkey:addonKey(a),lang:"Original",resId:a.url,subjectId:id,
      detailPath:"",isTv:D.type==="series"?1:0,fallbackSubjectId:"",fallbackDetailPath:""};
  }).filter(Boolean);
}

async function requestAddon(v,se,ep){
  const a=ADDONS.find(x=>x.url===v.resId&&x.enabled);
  if(!a){PROV_ERR[v.provider]="add-on was removed or switched off";return null}
  try{
    const series=!!v.isTv;
    const own=series&&D&&D.addonBase===a.base&&String(D.id)===v.subjectId&&D.addonVideoIds[(se||1)+":"+(ep||1)];
    const videoId=own||(series?v.subjectId+":"+(se||1)+":"+(ep||1):v.subjectId);
    const s=a.subtitles,type=series?"series":"movie";
    const wantSubs=!!(s&&s.types.includes(type)&&(!s.idPrefixes.length||s.idPrefixes.some(p=>videoId.startsWith(p))));
    const r=await provCall("addonStreams",a.url,a.name,type,videoId,wantSubs);
    if(!r||!r.ok){PROV_ERR[v.provider]=(r&&r.error)||"no response";return null}
    PROV_ERR[v.provider]="";
    const subs=r.subs||[];
    return {code:0,data:{hasResource:true,streams:(r.streams||[]).map(x=>({...x,subtitles:subs,_caps:subs}))}};
  }catch(e){PROV_ERR[v.provider]=String(e&&e.message||e).slice(0,80);return null}
}

// ---- settings ----
const swRow=(attr,id,name,note,on,extra)=>`<div class="set-row"><div class="set-row-text"><b>${esc(name)}</b>${note?`<small>${esc(note)}</small>`:""}</div>${extra||""}<button class="set-switch${on?" on":""}" ${attr}="${esc(id)}" role="switch" aria-checked="${!!on}" aria-label="${esc(name)}"></button></div>`;

function renderSources(){
  $("#provList").innerHTML=PROVS.map(p=>swRow("data-prov",p.k,p.n,"",!OFF.has(p.k))).join("");
  const addonList=$("#addonList");
  if(addonList) addonList.innerHTML="";
}
$("#provList").onclick=e=>{
  const k=e.target.dataset.prov;if(!k)return;
  OFF.has(k)?OFF.delete(k):OFF.add(k);
  saveJson("provOff1",[...OFF]);renderSources();
  // Refresh the catalogue immediately so enabled/disabled providers take effect
  // without requiring an app restart.
  if(typeof reset==="function")reset();
};
if($("#addonList")) $("#addonList").onclick=()=>{};
if($("#addonAdd")) $("#addonAdd").onclick=async()=>{
  const url=$("#addonUrl").value.trim(),msg=$("#addonMsg"),btn=$("#addonAdd");
  if(!url){msg.textContent="Paste a manifest URL first.";return}
  btn.disabled=true;msg.textContent="Checking add-on…";
  try{
    const r=await provCall("addonManifest",url);
    if(!r.ok)throw new Error(r.error);
    const a={...r.addon,enabled:true};
    ADDONS=ADDONS.filter(x=>x.url!==a.url).concat(a);
    saveJson("addons1",ADDONS);$("#addonUrl").value="";msg.textContent="Added "+a.name+".";renderSources();
  }catch(e){msg.textContent="Couldn't add it: "+e.message}
  btn.disabled=false;
};

// ---- Live TV ----
let LISTS=loadJson("m3u1",[]);          // {id,name,url} or {id,name,text}
let LIST_ID="",CHANNELS=[],SHOWN=0,SHOW_MAX=200,LIVE_REQ=0;
const liveMsg=t=>{$("#liveMsg").textContent=t||""};
// XXX / porn / erotic channels are always dropped; generic "18+" / "adult" groups are dropped only while the lock is ON.
const channelAllowed=c=>{const n=c.name+" "+c.group;
  if(/\b(xxx|porn\w*|erotic\w*)(?![a-z0-9])/i.test(n))return false;
  return !STRICT||!/\b(18\+|adults?)(?![a-z0-9])/i.test(n)};

function openLive(){
  renderTabs();
  if(!LIST_ID&&LISTS.length)selectList(LISTS[0].id);
  else renderChannels();   // the adult-content lock may have changed
}
function renderTabs(){
  $("#m3uTabs").innerHTML=LISTS.map(l=>`<button class="sn${l.id===LIST_ID?" on":""}" data-id="${esc(l.id)}">${esc(l.name)}</button>`).join("")+
    (LIST_ID?'<button class="sn" data-reload="1">↻ Reload</button><button class="sn" data-remove="1">Remove</button>':"");
}
function clearChannels(){CHANNELS=[];$("#chList").innerHTML="";$("#liveFilters").hidden=true;$("#chMore").hidden=true}
async function selectList(id){
  const l=LISTS.find(x=>x.id===id);if(!l)return;
  const req=++LIVE_REQ;
  LIST_ID=id;clearChannels();renderTabs();liveMsg("Loading playlist…");
  try{
    const r=await provCall("loadPlaylist",l.url||"",l.text||"");
    if(req!==LIVE_REQ)return;
    if(!r.ok)throw new Error(r.error);
    useChannels(r);
  }catch(e){if(req===LIVE_REQ)liveMsg("Couldn't load "+l.name+": "+e.message)}
}
function useChannels(r){
  CHANNELS=r.channels;
  const skipped=[r.drmSkipped?r.drmSkipped+" DRM-protected":"",r.unsupportedSkipped?r.unsupportedSkipped+" unsupported":""].filter(Boolean);
  liveMsg((skipped.length?"Skipped "+skipped.join(" and ")+" channels. ":"")+(r.truncated?"Only the first 15000 channels are shown.":""));
  const groups=[...new Set(CHANNELS.map(c=>c.group).filter(Boolean))].sort();
  $("#chGroup").innerHTML='<option value="">All categories</option>'+groups.map(g=>`<option>${esc(g)}</option>`).join("");
  $("#chQ").value="";$("#liveFilters").hidden=false;SHOW_MAX=200;renderChannels();
}
function renderChannels(){
  const q=$("#chQ").value.trim().toLowerCase(),g=$("#chGroup").value;
  const hits=[];
  CHANNELS.forEach((c,i)=>{if((!g||c.group===g)&&(!q||c.name.toLowerCase().includes(q))&&channelAllowed(c))hits.push(i)});
  $("#chList").innerHTML=hits.slice(0,SHOW_MAX).map(i=>{
    const c=CHANNELS[i];
    return `<button class="ch" data-i="${i}">${/^https?:/i.test(c.logo)?`<img loading="lazy" src="${esc(c.logo)}" alt="" onerror="this.remove()">`:""}<span>${esc(c.name)}<small>${esc(c.group)}</small></span></button>`;
  }).join("")||(CHANNELS.length?'<div class="msg">No channels match.</div>':"");
  $("#chMore").hidden=hits.length<=SHOW_MAX;
}
async function addList(entry){
  const req=++LIVE_REQ;
  liveMsg("Loading playlist…");
  try{
    const r=await provCall("loadPlaylist",entry.url||"",entry.text||"");
    if(!r.ok)throw new Error(r.error);
    if(req!==LIVE_REQ)return;
    LISTS=LISTS.filter(l=>!(entry.url&&l.url===entry.url)).concat(entry);
    const saved=saveJson("m3u1",LISTS);
    LIST_ID=entry.id;clearChannels();renderTabs();useChannels(r);
    if(!saved)liveMsg("Too large to remember: this playlist will be gone after you close the app.");
    $("#m3uUrl").value="";
  }catch(e){liveMsg("Couldn't add the playlist: "+e.message)}
}
$("#m3uAdd").onclick=()=>{
  const url=$("#m3uUrl").value.trim();if(!url){liveMsg("Paste a playlist link first.");return}
  let name="Playlist";try{name=new URL(url).hostname}catch(e){}
  addList({id:String(Date.now()),name,url});
};
$("#m3uFileBtn").onclick=()=>$("#m3uFile").click();
$("#m3uFile").onchange=async e=>{
  const f=e.target.files[0];e.target.value="";if(!f)return;
  if(f.size>5*1024*1024){liveMsg("That file is over 5 MB. Add it by link instead.");return}
  addList({id:String(Date.now()),name:f.name.replace(/\.m3u8?$/i,""),text:await f.text()});
};
$("#m3uTabs").onclick=e=>{
  const t=e.target.dataset;
  if(t.id)selectList(t.id);
  else if(t.reload)selectList(LIST_ID);
  else if(t.remove&&confirm("Remove this playlist?")){
    LISTS=LISTS.filter(l=>l.id!==LIST_ID);saveJson("m3u1",LISTS);LIST_ID="";LIVE_REQ++;
    clearChannels();liveMsg("");openLive();
  }
};
$("#chQ").oninput=()=>{SHOW_MAX=200;renderChannels()};
$("#chGroup").onchange=()=>{SHOW_MAX=200;renderChannels()};
$("#chMore").onclick=()=>{SHOW_MAX+=200;renderChannels()};
$("#chList").onclick=async e=>{
  const b=e.target.closest(".ch");if(!b)return;
  const c=CHANNELS[b.dataset.i];if(!c)return;
  if(!(window.Android&&Android.playNative)){liveMsg("Playback needs the Android app.");return}
  let type=c.type;
  if(!type){
    liveMsg("Opening "+c.name+"…");
    try{const r=await provCall("streamType",c.url,JSON.stringify(c.headers));if(!r.ok)throw new Error(r.error);type=r.type;liveMsg("")}
    catch(err){liveMsg("Couldn't open "+c.name+": "+err.message);return}
  }
  Android.playNative(JSON.stringify({title:c.name,baseTitle:c.name,path:"",movie:false,se:0,ep:0,epList:[],dubs:[],dubVers:[],dub:0,
    startPos:0,base:"",sources:[{url:c.url,type,q:0,headers:c.headers,provider:"Live TV",name:c.name}],subs:[]}));
};
