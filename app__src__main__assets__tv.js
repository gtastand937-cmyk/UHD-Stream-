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
