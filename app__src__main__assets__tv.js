(function(){
const KEY="ui_mode",q=s=>document.querySelector(s);
const st=document.createElement("style");
st.textContent=`
html.tv{font-size:19px}
html.tv :focus{outline:4px solid #ffd45a!important;outline-offset:2px}
html.tv #bnav{top:0;bottom:0;left:0;right:auto;width:104px;height:100%;flex-direction:column;justify-content:center;transform:none;border-radius:0}
html.tv body{padding-left:104px}
html.tv #grid{grid-template-columns:repeat(auto-fill,minmax(170px,1fr))}
#tvPick{position:fixed;inset:0;z-index:100000;background:#0b0a07;color:#fff;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:16px}
#tvPick button,.tvm{font-size:1.1rem;padding:14px 28px;border-radius:12px;border:2px solid #8a7434;background:#1b180f;color:#fff}
#tvPick button:focus{outline:4px solid #ffd45a}`;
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
function focus(el){if(!el.hasAttribute("tabindex"))el.tabIndex=-1;el.focus({preventScroll:true});el.scrollIntoView({block:"nearest",inline:"nearest"})}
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
})();
