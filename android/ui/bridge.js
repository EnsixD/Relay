if(Native.landing()){
 document.documentElement.classList.add('landing')
 const mark=document.querySelector('header img')
 const align=()=>{
   const r=mark.getBoundingClientRect()
   Native.destination(r.left+r.width/2,r.top+r.height/2,r.width,window.innerWidth)
 }
 requestAnimationFrame(align)
 const observer=new MutationObserver(()=>{
   if(!document.documentElement.classList.contains('landing')){
     observer.disconnect()
     window.removeEventListener('resize',align)
   }
 })
 observer.observe(document.documentElement,{attributes:true,attributeFilter:['class']})
 window.addEventListener('resize',align)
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
