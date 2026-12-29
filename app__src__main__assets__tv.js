(function(){
const KEY="ui_mode",q=s=>document.querySelector(s);
const st=document.createElement("style");
st.textContent=`
html.tv{font-size:16px;scroll-behavior:smooth;--g:#ffffff;--rail:64px}
html.tv body{padding:0 0 0 var(--rail);background:#111111!important}
html.tv *{backdrop-filter:none!important}
html.tv #bnav{position:fixed;inset:0 auto 0 0;width:var(--rail);height:100%;display:flex;flex-direction:column;justify-content:center;gap:14px;padding:0 10px;transform:none;margin:0;border:0;border-radius:0;background:linear-gradient(90deg,#0f0f0f 55%,#000000cc)!important}
html.tv .nb{flex:0 0 auto;width:100%;padding:14px 0;border-radius:16px;font-size:.7rem}
html.tv .nb.on{color:var(--g);background:#ffffff1c}
html.tv header{padding:22px 48px 12px!important;border:0;background:linear-gradient(#111111 65%,#111111ee)!important}
html.tv .spotlight{margin:8px 48px 18px;min-height:56vh;aspect-ratio:auto;border-radius:24px;overflow:hidden;box-shadow:0 24px 60px #000000aa}
html.tv .spotlight-copy{max-width:52%;padding-left:20px}
html.tv #spot-title{font-size:2.8rem;line-height:1.05}
html.tv .spot-cta{font-size:1rem;padding:14px 34px;border-radius:40px}
html.tv .shelf-track{gap:22px!important;padding:18px 48px 24px!important;scroll-padding:0 48px}
html.tv .shelf-card{flex:0 0 178px!important;width:178px}
html.tv #grid{grid-template-columns:repeat(auto-fill,minmax(172px,1fr));gap:26px 22px;padding:20px 48px 48px;max-width:none}
html.tv .c{animation:none!important;border:0!important;border-radius:14px!important;transition:transform .18s,box-shadow .18s;scroll-margin:130px 48px}
html.tv :focus{outline:3px solid var(--g)!important;outline-offset:3px;box-shadow:0 0 0 7px #ffffff26,0 14px 34px #000000cc!important}
html.tv .c:focus{position:relative;z-index:3}
html.tv #det .hero{position:fixed;inset:0;height:100vh;z-index:0}
html.tv #det .hero::after{background:linear-gradient(90deg,#111111 22%,#111111d9 48%,#11111133),linear-gradient(transparent 55%,#111111)}
html.tv #det .body{margin:0;max-width:66%;padding:11vh 48px 60px 76px}
html.tv #det .body h2{font-size:2.7rem;line-height:1.08}
html.tv .page-panel{max-width:900px;margin:0 auto;padding:28px 48px}
html.tv .set-row{padding:18px 22px;min-height:68px}
html.tv .cardbox{border-radius:18px}
#tvPick{position:fixed;inset:0;z-index:100000;background:radial-gradient(circle at 50% 0,#1e1e1e,#111111 65%);color:#fefcf9;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:28px;text-align:center}
.tvm{font-size:1.1rem;padding:16px 28px;margin:6px;border-radius:16px;border:2px solid #fefcf91f;background:#1a1a1a;color:#fefcf9}
#tvPick .tvm{width:200px;height:150px;font-size:1.3rem;border-radius:24px}
#tvPick .tvm:focus{outline:3px solid #ffffff}`;
document.head.appendChild(st);

const st2=document.createElement("style");
st2.textContent=`
html.tv #pload{background:#000}
html.tv #pload .pl-frame,html.tv #pload .pl-title,html.tv #pload #plX{display:none!important}
html.tv #pload .pl-line{width:240px}
html.tv #pload .pl-txt{font-size:14px}
.tvsel{display:none}
html.tv .tvsel{display:inline-flex;align-items:center;min-height:44px;padding:0 20px;border-radius:12px;border:1px solid #fefcf924;background:#1a1a1a;color:#fefcf9;font-size:.95rem;font-weight:700}
html.tv select[data-proxied]{display:none!important}
html.tv #spotlight{display:none!important}
html.tv header{display:flex!important;flex-wrap:nowrap!important;align-items:center;gap:28px!important;height:60px;padding:0 48px!important;position:sticky;top:0;background:#111111!important;border-bottom:1px solid #fefcf912}
html.tv header h1{font-size:1.15rem;margin:0;flex:none}
html.tv header .row{flex:none}
html.tv .tabs{flex:1;margin:0!important;gap:4px!important}
html.tv .tab{padding:8px 16px!important;font-size:.85rem!important;border-radius:20px!important;border:0!important;box-shadow:none!important}
html.tv .tab.on{background:#ffffff!important;color:#161616!important}
html.tv #q{width:240px;flex:none;height:38px;font-size:.85rem;margin:0!important;border-radius:20px}
html.tv main{padding-top:6px}
html.tv #shelves [class*=head],html.tv #shelves h2,html.tv #shelves h3{font-size:1rem!important;margin:10px 48px 0!important;line-height:1.2}
html.tv .shelf-track{padding:10px 48px 14px!important;gap:16px!important}
html.tv .shelf-card{flex:0 0 138px!important;width:138px}
html.tv #grid{grid-template-columns:repeat(auto-fill,minmax(138px,1fr));gap:20px 16px;padding:12px 48px 40px}
html.tv .c .t{font-size:.72rem;padding:6px 4px}
html.tv #det .hero{inset:0 0 0 auto;width:40vw;height:100vh;opacity:.9}
html.tv #det .hero::after{background:linear-gradient(90deg,#111111,#11111100 55%),linear-gradient(0deg,#111111,#11111100 40%)}
html.tv #det .body{max-width:58%;padding:9vh 40px 48px 88px;margin:0}
html.tv #det .body h2{font-size:2.1rem}
html.tv #det .body>div[style*="display:flex"]{flex-wrap:wrap;gap:14px!important;margin:22px 0!important}
html.tv #det .play{flex:0 0 auto!important;width:auto!important;min-width:160px;padding:14px 26px!important;border-radius:14px;font-size:1rem}
html.tv #dlb::after{content:" Download"}
html.tv #det .body p{font-size:.95rem;line-height:1.55;color:#c0c0c0}
html.tv #det .sn,html.tv #det .ep{padding:10px 18px!important;font-size:.9rem!important;margin:0 10px 10px 0;border-radius:12px}
html.tv #dlModal{background:#000000ee}
html.tv #dlModal .dls{max-width:1040px;height:88vh;margin:6vh auto;border-radius:24px;border:1px solid #fefcf91a;background:#151515;font-size:1rem}
html.tv #dlModal .dls-head{padding:22px 32px}
html.tv #dlModal .dls-scroll{padding:8px 32px 28px}
html.tv #dlModal .dls-sec{margin-bottom:22px}
html.tv #dlModal .dls-sh h4{font-size:.9rem;letter-spacing:.08em;text-transform:uppercase;color:#ffffff}
html.tv #dlModal button,html.tv #dlModal [tabindex]{min-height:52px;border-radius:14px;font-size:.95rem}
html.tv #dlModal :focus{background:#ffffff2e!important;transform:none}
html.tv .dl-card{padding:16px 20px}
@media (max-height:560px){
html.tv{font-size:14px}
html.tv header{height:46px}
html.tv #dlModal{background:#0f0f0f}
html.tv #dlModal .dls{max-width:none;width:100%;height:100%;margin:0;border-radius:0;border:0}
html.tv #dlModal .dls-head{padding:8px 24px}
html.tv #dlModal .dls-scroll{padding:4px 24px 8px;flex:1 1 auto;min-height:0}
html.tv #dlModal .dls-sec{margin-bottom:10px}
html.tv #dlModal button,html.tv #dlModal [tabindex]{min-height:38px}
html.tv #dlModal .dls-foot{display:flex;align-items:center;gap:16px;padding:8px 24px;flex:none}
html.tv #dlModal .dls-sum{flex:1;font-size:.8rem}
html.tv #dlGo{flex:0 0 220px;min-height:40px;padding:0 16px}
html.tv #det .body{padding:5vh 24px 32px 64px}
html.tv #det .body h2{font-size:1.6rem}
html.tv #det .body>div[style*="display:flex"]{flex-wrap:nowrap;gap:10px!important;margin:12px 0!important}
html.tv #det .play{min-width:0;padding:10px 16px!important;font-size:.85rem}
html.tv #det .hero{width:34vw}
}`;

document.head.appendChild(st2);

const st3=document.createElement("style");
st3.textContent=`
html.tv #bnav{gap:6px;padding:0;align-items:center;background:#111111!important;border-right:1px solid #fefcf910!important}
html.tv .nb{width:44px!important;height:44px;padding:0!important;border-radius:12px;display:grid;place-items:center;color:#a1a1a1}
html.tv .nb span{display:none}
html.tv .nb i{display:grid;place-items:center;font-style:normal}
html.tv .nb svg,.tvlogo svg{width:22px;height:22px;stroke:currentColor;fill:none;stroke-width:1.8;stroke-linecap:round;stroke-linejoin:round}
html.tv .nb.on{color:#ffffff;background:#ffffff18}
.tvlogo{display:none}
html.tv .tvlogo{display:grid;place-items:center;width:38px;height:38px;border-radius:11px;background:linear-gradient(135deg,#cacaca,#ffffff);margin-bottom:18px;color:#161616}
html.tv .tvlogo svg{stroke:none;fill:#161616;width:18px;height:18px}
.tvback{display:none}
html.tv .tvback{display:inline-flex;align-items:center;gap:8px;margin:14px 0 4px;height:38px;padding:0 18px;border-radius:20px;border:1px solid #fefcf924;background:#fefcf90a;color:#fefcf9;font-size:.85rem}
html.tv .back{width:auto!important;height:38px!important;padding:0 18px!important;border-radius:20px!important;font-size:.85rem!important;top:12px!important;left:80px!important}
html.tv .back::after{content:" Back"}
html.tv header{padding-left:32px!important}
html.tv #det .body{padding-top:9vh}
#tvSel{position:fixed;inset:0;z-index:100001;background:#000000dd;display:flex;align-items:center;justify-content:center}
#tvSel div{background:#171717;border:1px solid #fefcf91a;border-radius:20px;padding:16px;min-width:300px;max-height:80vh;overflow:auto;display:flex;flex-direction:column;gap:8px}
#tvSel h4{margin:0 6px 6px;color:#ffffff;font-size:.8rem;letter-spacing:.08em;text-transform:uppercase}
#tvSel button{height:46px;border-radius:12px;border:1px solid #fefcf914;background:#1b1b1b;color:#fefcf9;font-size:.95rem;text-align:left;padding:0 18px}
#tvSel button.on{background:#ffffff;color:#161616;font-weight:700}
html.tv #dlModal .dls{max-width:none;width:100%;height:100%;margin:0;border:0;border-radius:0;background:#111111}
html.tv #dlModal .dls-head{display:flex;align-items:center;gap:18px;padding:10px 32px;border-bottom:1px solid #fefcf912}
html.tv #dlCancelX{font-size:0!important;width:auto!important;height:38px;min-height:0!important;padding:0 18px;border-radius:20px!important;border:1px solid #fefcf924;background:#fefcf90a;color:#fefcf9;order:-1}
html.tv #dlCancelX::after{content:"← Back";font-size:.85rem}
html.tv #dlModal .dls-scroll{display:grid;grid-template-columns:1fr 1.5fr 1fr;grid-template-rows:auto 1fr 1fr;gap:14px;padding:14px 32px;overflow:hidden;flex:1 1 auto;min-height:0}
html.tv #dlScopeWrap{grid-column:1/-1;grid-row:1}
html.tv #dlModal .dls-sec{margin:0;padding:12px 14px;overflow:auto;background:#171717;border:1px solid #fefcf90f;border-radius:16px;min-height:0}
html.tv #dlModal .dls-sec:nth-of-type(1){grid-column:1;grid-row:2/4}
html.tv #dlModal .dls-sec:nth-of-type(2){grid-column:2;grid-row:2/4}
html.tv #dlModal .dls-sec:nth-of-type(3){grid-column:3;grid-row:2}
html.tv #dlModal .dls-sec:nth-of-type(4){grid-column:3;grid-row:3}
html.tv #dlModal .dls-foot{display:flex;align-items:center;gap:16px;padding:10px 32px;border-top:1px solid #fefcf912;flex:none}
html.tv #dlModal .dls-sum{flex:1;font-size:.8rem;color:#b4b4b4}
html.tv #dlGo{flex:0 0 240px;min-height:42px;padding:0 16px;border-radius:12px}
html.tv #dlModal :focus{background:#ffffff26!important;transform:none!important}`;
document.head.appendChild(st3);
const ICON={home:'<path d="M3 11l9-8 9 8M5 10v10h5v-6h4v6h5V10"/>',live:'<rect x="3" y="5" width="18" height="12" rx="2"/><path d="M8 21h8M12 17v4"/>',downloads:'<path d="M12 4v11M7 11l5 5 5-5M5 20h14"/>',settings:'<circle cx="12" cy="12" r="3"/><path d="M12 2v3M12 19v3M2 12h3M19 12h3M5 5l2 2M17 17l2 2M19 5l-2 2M7 17l-2 2"/>'};
ICON.files='<path d="M3 6h6l2 2h10v11H3z"/>';
document.querySelectorAll("#bnav .nb").forEach(b=>{const i=b.querySelector("i");if(i)i.innerHTML='<svg viewBox="0 0 24 24">'+(ICON[b.dataset.nav]||"")+'</svg>';b.title=b.dataset.nav});
const lg=document.createElement("div");lg.className="tvlogo";lg.innerHTML='<svg viewBox="0 0 24 24"><path d="M7 4l13 8-13 8z"/></svg>';
q("#bnav").prepend(lg);
document.querySelectorAll(".page-panel").forEach(p=>{const b=document.createElement("button");b.className="tvback";b.textContent="← Back";b.onclick=()=>switchNav("home");p.prepend(b)});
const EM=/^[\p{Extended_Pictographic}\uFE0F\u200d\s]+/u;let raf=0;
function clean(){raf=0;document.querySelectorAll("button,.tab,.spot-cta,.sn").forEach(b=>{if(b.children.length||!EM.test(b.textContent))return;const t=b.textContent.replace(EM,"");if(t)b.textContent=t})}
new MutationObserver(()=>{if(mode==="tv"&&!raf)raf=requestAnimationFrame(clean)}).observe(document.body,{subtree:true,childList:true,characterData:true});
function openSel(sel){
  if(q("#tvSel"))return;
  const o=document.createElement("div");o.id="tvSel";
  const box=document.createElement("div");box.innerHTML="<h4>"+(sel.getAttribute("aria-label")||"Choose")+"</h4>";
  [...sel.options].forEach(op=>{const b=document.createElement("button");b.textContent=op.text;if(op.value===sel.value)b.className="on";
    b.onclick=()=>{sel.value=op.value;sel.dispatchEvent(new Event("input",{bubbles:true}));sel.dispatchEvent(new Event("change",{bubbles:true}));o.remove();focus(sel._px||sel)};box.appendChild(b)});
  const c=document.createElement("button");c.textContent="Cancel";c.onclick=()=>{o.remove();focus(sel._px||sel)};box.appendChild(c);
  o.appendChild(box);document.body.appendChild(o);focus(box.querySelector(".on")||box.querySelector("button"));
}
let selT=0;
const selHit=e=>{if(mode!=="tv"||!e.target.closest)return;const sel=e.target.closest("select");if(!sel)return;e.preventDefault();e.stopPropagation();
  if(e.type==="click"||e.type==="touchend"){if(Date.now()-selT<400)return;selT=Date.now();openSel(sel)}};
["mousedown","touchstart","click","touchend"].forEach(t=>document.addEventListener(t,selHit,{capture:true,passive:false}));
document.addEventListener("keydown",e=>{if((e.key==="Escape"||e.key==="Backspace")&&q("#tvSel")&&!e.target.matches("input"))q("#tvSel button:last-child").click()},true);
let mode=localStorage.getItem(KEY);
function apply(m){
  mode=m;localStorage.setItem(KEY,m);
  document.documentElement.classList.toggle("tv",m==="tv");
  try{Android.setUiMode(m)}catch(e){}
  document.querySelectorAll(".tvm").forEach(b=>b.style.borderColor=b.dataset.m===m?"#ffffff":"");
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
const pxd=new WeakSet();let pxRaf=0;
function proxySelects(){pxRaf=0;document.querySelectorAll("select").forEach(sel=>{
  if(pxd.has(sel)||sel.closest("#pl"))return;pxd.add(sel);
  const b=document.createElement("button");b.type="button";b.className="tvsel set-pill";
  const lab=()=>{const o=sel.options[sel.selectedIndex];b.textContent=(o?o.text:"Select")+"  ▾"};
  lab();b.onclick=()=>openSel(sel);sel.addEventListener("change",lab);
  new MutationObserver(lab).observe(sel,{childList:true,subtree:true});
  sel._px=b;sel.setAttribute("data-proxied","1");sel.after(b);
})}
proxySelects();
new MutationObserver(()=>{if(!pxRaf)pxRaf=requestAnimationFrame(proxySelects)}).observe(document.body,{subtree:true,childList:true});
const shown=el=>{const r=el.getBoundingClientRect(),s=getComputedStyle(el);return r.width>0&&r.height>0&&s.visibility!=="hidden"&&s.pointerEvents!=="none"};
function scope(){
  for(const s of ["#tvSel","#tvPick","#uhdConfirm","#favModal","#dlModal","#pl","#set","#det"]){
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
  if(e.key==="Enter"||e.keyCode===13||e.keyCode===23){
    // a remote's OK button doesn't open a <select>, so open our own list
    if(a.tagName==="SELECT"){e.preventDefault();openSel(a);return}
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
