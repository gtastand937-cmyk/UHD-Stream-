(function(){
const KEY="ui_mode",q=s=>document.querySelector(s);
const st=document.createElement("style");
st.textContent=`
html.tv{font-size:18px;scroll-behavior:smooth;--g:#e9c77b;--rail:92px}
html.tv body{padding:0 0 0 var(--rail);background:#07070a!important}
html.tv *{backdrop-filter:none!important}
html.tv #bnav{position:fixed;inset:0 auto 0 0;width:var(--rail);height:100%;display:flex;flex-direction:column;justify-content:center;gap:14px;padding:0 10px;transform:none;margin:0;border:0;border-radius:0;background:linear-gradient(90deg,#000 55%,#000c)!important}
html.tv .nb{flex:0 0 auto;width:100%;padding:14px 0;border-radius:16px;font-size:.7rem}
html.tv .nb.on{color:var(--g);background:#e9c77b1c}
html.tv header{padding:22px 48px 12px!important;border:0;background:linear-gradient(#07070a 65%,#07070aee)!important}
html.tv .spotlight{margin:8px 48px 18px;min-height:56vh;aspect-ratio:auto;border-radius:24px;overflow:hidden;box-shadow:0 24px 60px #000a}
html.tv .spotlight-copy{max-width:52%;padding-left:20px}
html.tv #spot-title{font-size:2.8rem;line-height:1.05}
html.tv .spot-cta{font-size:1rem;padding:14px 34px;border-radius:40px}
html.tv .shelf-track{gap:22px!important;padding:18px 48px 24px!important;scroll-padding:0 48px}
html.tv .shelf-card{flex:0 0 178px!important;width:178px}
html.tv #grid{grid-template-columns:repeat(auto-fill,minmax(172px,1fr));gap:26px 22px;padding:20px 48px 48px;max-width:none}
html.tv .c{animation:none!important;border:0!important;border-radius:14px!important;transition:transform .18s,box-shadow .18s;scroll-margin:130px 48px}
html.tv :focus{outline:3px solid var(--g)!important;outline-offset:3px;box-shadow:0 0 0 7px #e9c77b26,0 14px 34px #000c!important}
html.tv .c:focus{transform:scale(1.09);position:relative;z-index:3}
html.tv button:focus{transform:scale(1.05)}
html.tv #det .hero{position:fixed;inset:0;height:100vh;z-index:0}
html.tv #det .hero::after{background:linear-gradient(90deg,#07070a 22%,#07070ad9 48%,#07070a33),linear-gradient(transparent 55%,#07070a)}
html.tv #det .body{margin:0;max-width:66%;padding:11vh 48px 60px 76px}
html.tv #det .body h2{font-size:2.7rem;line-height:1.08}
html.tv .page-panel{max-width:900px;margin:0 auto;padding:28px 48px}
html.tv .set-row{padding:18px 22px;min-height:68px}
html.tv .cardbox{border-radius:18px}
#tvPick{position:fixed;inset:0;z-index:100000;background:radial-gradient(circle at 50% 0,#2a2113,#07070a 65%);color:#fff;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:28px;text-align:center}
.tvm{font-size:1.1rem;padding:16px 28px;margin:6px;border-radius:16px;border:2px solid #ffffff1f;background:#15131a;color:#fff}
#tvPick .tvm{width:200px;height:150px;font-size:1.3rem;border-radius:24px}
#tvPick .tvm:focus{outline:3px solid #e9c77b;transform:scale(1.07)}`;
document.head.appendChild(st);

const st2=document.createElement("style");
st2.textContent=`
html.tv #spotlight{display:none!important}
html.tv header{display:flex!important;flex-wrap:nowrap!important;align-items:center;gap:28px!important;height:60px;padding:0 48px!important;position:sticky;top:0;background:#07070a!important;border-bottom:1px solid #ffffff12}
html.tv header h1{font-size:1.15rem;margin:0;flex:none}
html.tv header .row{flex:none}
html.tv .tabs{flex:1;margin:0!important;gap:4px!important}
html.tv .tab{padding:8px 16px!important;font-size:.85rem!important;border-radius:20px!important;border:0!important;box-shadow:none!important}
html.tv .tab.on{background:#e9c77b!important;color:#16120a!important}
html.tv #q{width:240px;flex:none;height:38px;font-size:.85rem;margin:0!important;border-radius:20px}
html.tv main{padding-top:6px}
html.tv #shelves [class*=head],html.tv #shelves h2,html.tv #shelves h3{font-size:1rem!important;margin:10px 48px 0!important;line-height:1.2}
html.tv .shelf-track{padding:10px 48px 14px!important;gap:16px!important}
html.tv .shelf-card{flex:0 0 138px!important;width:138px}
html.tv #grid{grid-template-columns:repeat(auto-fill,minmax(138px,1fr));gap:20px 16px;padding:12px 48px 40px}
html.tv .c .t{font-size:.72rem;padding:6px 4px}
html.tv .c:focus{transform:scale(1.07)}
html.tv #det .hero{inset:0 0 0 auto;width:40vw;height:100vh;opacity:.9}
html.tv #det .hero::after{background:linear-gradient(90deg,#07070a,#07070a00 55%),linear-gradient(0deg,#07070a,#07070a00 40%)}
html.tv #det .body{max-width:58%;padding:9vh 40px 48px 88px;margin:0}
html.tv #det .body h2{font-size:2.1rem}
html.tv #det .body>div[style*="display:flex"]{flex-wrap:wrap;gap:14px!important;margin:22px 0!important}
html.tv #det .play{flex:0 0 auto!important;width:auto!important;min-width:160px;padding:14px 26px!important;border-radius:14px;font-size:1rem}
html.tv #dlb::after{content:" Download"}
html.tv #det .body p{font-size:.95rem;line-height:1.55;color:#cfc8b8}
html.tv #det .sn,html.tv #det .ep{padding:10px 18px!important;font-size:.9rem!important;margin:0 10px 10px 0;border-radius:12px}
html.tv #dlModal{background:#000e}
html.tv #dlModal .dls{max-width:1040px;height:88vh;margin:6vh auto;border-radius:24px;border:1px solid #ffffff1a;background:#0c0c10;font-size:1rem}
html.tv #dlModal .dls-head{padding:22px 32px}
html.tv #dlModal .dls-scroll{padding:8px 32px 28px}
html.tv #dlModal .dls-sec{margin-bottom:22px}
html.tv #dlModal .dls-sh h4{font-size:.9rem;letter-spacing:.08em;text-transform:uppercase;color:#e9c77b}
html.tv #dlModal button,html.tv #dlModal [tabindex]{min-height:52px;border-radius:14px;font-size:.95rem}
html.tv #dlModal :focus{background:#e9c77b2e!important;transform:none}
html.tv .dl-card{padding:16px 20px}`;
document.head.appendChild(st2);
let mode=localStorage.getItem(KEY);
function apply(m){
  mode=m;localStorage.setItem(KEY,m);
  document.documentElement.classList.toggle("tv",m==="tv");
  try{Android.setUiMode(m)}catch(e){}
  document.querySelectorAll(".tvm").forEach(b=>b.style.borderColor=b.dataset.m===m?"#ffd45a":"");
}
const btns='<button class="tvm" data-m="mobile">📱 Mobile</button> <button class="tvm" data-m="tv">📺 TV</button>';
const g=document.createElement("div");g.className="set-group";
g.innerHTML='<div class="set-title">Device mode</div><div class="cardbox"><div class="set-row">'+btns+'</div></div>';
q("#setPanel h2").after(g);
g.onclick=e=>{if(e.target.dataset.m)apply(e.target.dataset.m)};
if(mode)apply(mode);else{
  const p=document.createElement("div");p.id="tvPick";
  p.innerHTML="<h2>Which device is this?</h2><div>"+btns+"</div><small>You can change this in Settings.</small>";
  document.body.appendChild(p);
  p.onclick=e=>{const m=e.target.dataset.m;if(m){p.remove();apply(m)}};
  p.querySelector('[data-m="tv"]').focus();
}
const shown=el=>{const r=el.getBoundingClientRect(),s=getComputedStyle(el);return r.width>0&&r.height>0&&s.visibility!=="hidden"&&s.pointerEvents!=="none"};
function scope(){
  for(const s of ["#tvPick","#uhdConfirm","#dlModal","#pl","#set","#det"]){
    const el=q(s);if(el&&shown(el)&&(!["#pl","#set","#det"].includes(s)||el.classList.contains("open")))return el;
  }
  return document.body;
}
function items(){
  return [...scope().querySelectorAll("*")].filter(el=>(el.matches("button,a[href],input,select,textarea,.c,.ep")||
    (getComputedStyle(el).cursor==="pointer"&&getComputedStyle(el.parentElement).cursor!=="pointer"))&&!el.disabled&&shown(el));
}
function focus(el){if(!el.hasAttribute("tabindex"))el.tabIndex=-1;el.focus({preventScroll:true});el.scrollIntoView({block:el.closest("#bnav,header")?"nearest":"center",inline:"center"})}
document.addEventListener("keydown",e=>{
  const picking=!!q("#tvPick");
  if(mode!=="tv"&&!picking)return;
  const a=document.activeElement,list=items(),inside=list.includes(a);
  if(e.key==="Enter"){
    if(inside&&!a.matches("button,a,input,select,textarea")){e.preventDefault();a.click()}
    return;
  }
  const d={ArrowLeft:[-1,0],ArrowRight:[1,0],ArrowUp:[0,-1],ArrowDown:[0,1]}[e.key];
  if(!d||(d[0]&&a.matches("input,textarea")))return;
  e.preventDefault();
  if(!inside){if(list[0])focus(list[0]);return}
  const c=el=>{const r=el.getBoundingClientRect();return[r.left+r.width/2,r.top+r.height/2]},o=c(a);
  let best,score=Infinity;
  for(const el of list){
    if(el===a)continue;
    const p=c(el),x=p[0]-o[0],y=p[1]-o[1],along=x*d[0]+y*d[1],off=Math.abs(x*d[1])+Math.abs(y*d[0]);
    if(along>4&&along+off*3<score){score=along+off*3;best=el}
  }
  if(best)focus(best);else window.scrollBy(0,d[1]*200);
},true);
let last=scope(),memo=new Map(),cur=null;
document.addEventListener("focusin",e=>{cur=e.target});
new MutationObserver(()=>{
  const now=scope();if(now===last||mode!=="tv")return;
  memo.set(last,cur);last=now;
  setTimeout(()=>{const l=items(),old=memo.get(now),el=l.includes(old)?old:l.find(x=>!x.matches(".back"))||l[0];if(el)focus(el)},350);
}).observe(document.body,{subtree:true,attributes:true,attributeFilter:["class","style"],childList:true});
})();
