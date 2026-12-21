// The very same DOM element is used for launch and for the header.
if(Native.landing()&&!matchMedia('(prefers-reduced-motion: reduce)').matches){
 const root=document.documentElement,mark=document.querySelector('#brandMark')
 const cover=document.querySelector('#curtain'),title=cover.querySelector('span')
 root.classList.add('landing')
 const place=()=>{
   const r=document.querySelector('#brandSlot').getBoundingClientRect()
   return 'translate3d('+(innerWidth/2-r.left-r.width/2)+'px,'+(innerHeight/2-24-r.top-r.height/2)+'px,0)'
 }
 let center=place()
 mark.style.transform=center+' scale(.2)'
 let launched=false
 function start(){
   if(launched)return
   center=place()
   launched=true
   const curve='cubic-bezier(.2,.82,.22,1)'
   const intro=mark.animate([
     {transform:center+' scale(.2)',offset:0,easing:curve},
     {transform:center+' scale(1.035)',offset:.185,easing:curve},
     {transform:center+' scale(1)',offset:.3},
     {transform:center+' scale(1)',offset:.693,easing:'cubic-bezier(.56,0,.2,1)'},
     {transform:'translate3d(0,0,0) scale(.28125)',offset:1}
   ],{duration:2080,fill:'both'})
   const animations=[intro]
   mark.querySelectorAll('path').forEach((path,i)=>{
     animations.push(path.animate([
        {transform:'translate3d('+((i-1)*15)+'px,22px,0)',opacity:0},
        {transform:'translate3d(0,-1px,0)',opacity:1,offset:.77},
        {transform:'none',opacity:1}
     ],{delay:210+i*180,duration:565,easing:curve,fill:'both'}))
   })
   animations.push(title.animate([
     {opacity:0,transform:'translate3d(0,12px,0)',easing:curve},
     {opacity:1,transform:'none',offset:.39},
     {opacity:1,transform:'none',offset:.7},
     {opacity:0,transform:'translate3d(0,-6px,0)'}
   ],{delay:890,duration:785,fill:'both'}))
   animations.push(cover.animate([{opacity:1},{opacity:0}],{delay:1510,duration:530,easing:'ease-in-out',fill:'both'}))
   function finish(){
     mark.style.removeProperty('transform')
     root.classList.remove('landing')
     animations.forEach(a=>a.cancel())
   }
   intro.onfinish=finish
 }
 window.firstFrame=()=>requestAnimationFrame(()=>requestAnimationFrame(start))
 // Older WebViews can omit the visual-state callback when the window was hidden.
 window.addEventListener('load',()=>setTimeout(start,1250),{once:true})
}
const pendingRPC=new Map()
let seq=0,refreshCallback,progressCallback
function request(params){
 return new Promise(resolve=>{
   const id=++seq
   pendingRPC.set(id,resolve)
   Native.send(id,JSON.stringify({...params,ru:document.documentElement.lang==="ru"}))
 })
}
window.resultRelay=(id,data)=>{
 const resolve=pendingRPC.get(id)
 pendingRPC.delete(id)
 if(resolve)resolve(data)
}
window.wakeRelay=()=>refreshCallback?.()
window.progressRelay=p=>progressCallback?.(p)
window.relay={
 request,
 install:async key=>(await request({action:'install',key})).ok,
 onRefresh:f=>refreshCallback=f,
 onProgress:f=>progressCallback=f,
 choose:async mode=>(await request({action:'choose',mode})).value||'',
 window:()=>Native.background()
}
