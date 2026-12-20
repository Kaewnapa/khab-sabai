/* ภาพ 3D ทางแยกข้างหน้า — วาดเองจากข้อมูลถนนจริง (OpenStreetMap) ไม่ต้องใช้คีย์ ไม่เสียเงิน
   - ถนนกว้างตามประเภท, สะพาน/ทางยกระดับลอยขึ้นจริงพร้อมเสาและเงา, ตึกเป็นกล่อง 3D
   - เส้นทางที่ต้องไปเป็นแถบสีน้ำเงินพร้อมหัวลูกศร และมีรถของเราวิ่งเข้าหาทางแยก */
(function(){
const RAD=Math.PI/180, ER=6371000;
const ROADW={motorway:15,trunk:13,primary:11,secondary:9.5,tertiary:8,minor:6.5,service:4.5,busway:7,raceway:8};
const LEVEL=8;            // ความสูงต่อชั้นของสะพาน (เมตร)
const BOX={x0:-180,x1:180,y0:-120,y1:230};

function frame(loc,h){
  const k=Math.cos(loc[1]*RAD),c=Math.cos(h),s=Math.sin(h);
  return p=>{const dx=(p[0]-loc[0])*RAD*ER*k,dy=(p[1]-loc[1])*RAD*ER;return [dx*c-dy*s,dx*s+dy*c];};
}
const inBox=q=>q[0]>BOX.x0&&q[0]<BOX.x1&&q[1]>BOX.y0&&q[1]<BOX.y1;
function hitBox(pts){let x0=1e9,x1=-1e9,y0=1e9,y1=-1e9;for(const q of pts){if(q[0]<x0)x0=q[0];if(q[0]>x1)x1=q[0];if(q[1]<y0)y0=q[1];if(q[1]>y1)y1=q[1];}return x1>BOX.x0&&x0<BOX.x1&&y1>BOX.y0&&y0<BOX.y1;}
function linesOf(g){return !g?[]:g.type==='LineString'?[g.coordinates]:g.type==='MultiLineString'?g.coordinates:[];}
function ringsOf(g){return !g?[]:g.type==='Polygon'?[g.coordinates[0]]:g.type==='MultiPolygon'?g.coordinates.map(p=>p[0]):[];}

/* ---------- เตรียมข้อมูล (ทำครั้งเดียวต่อหนึ่งทางแยก) ----------
   roads, buildings: GeoJSON features (lng/lat) ; loc: จุดเลี้ยว ; heading: ทิศที่วิ่งเข้าหา (องศา)
   routeLL: จุดของเส้นทางรอบ ๆ ทางแยก (lng/lat) */
function build(roads,buildings,loc,heading,routeLL){
  const L=frame(loc,heading*RAD);
  const lines=[], ground=new Map(), key=p=>Math.round(p[0]/4)+','+Math.round(p[1]/4);
  for(const f of roads){
    const p=f.properties||{};let w=ROADW[p.class];
    if(!w||p.brunnel==='tunnel')continue;
    if(p.ramp==1||p.ramp===true)w*=.72;
    const top=p.brunnel==='bridge'?Math.max(1,Math.min(3,+p.layer||1))*LEVEL:0;
    for(const ln of linesOf(f.geometry)){
      const pts=ln.map(L);if(pts.length<2||!hitBox(pts))continue;
      lines.push({pts,w,top,cls:p.class});
      if(!top)for(const q of pts){const k=key(q);(ground.get(k)||ground.set(k,[]).get(k)).push(q);}
    }
  }
  // ปลายสะพานที่ต่อกับถนนพื้นดิน → ค่อย ๆ ลาดลง
  const touchesGround=q=>{const gx=Math.round(q[0]/4),gy=Math.round(q[1]/4);
    for(let i=-1;i<=1;i++)for(let j=-1;j<=1;j++){const a=ground.get((gx+i)+','+(gy+j));if(a&&a.some(g=>Math.hypot(g[0]-q[0],g[1]-q[1])<3.5))return true;}return false;};
  const segs=[];
  let lid=0;
  for(const ln of lines){
    const P=ln.pts,cum=[0];lid++;
    for(let i=1;i<P.length;i++)cum.push(cum[i-1]+Math.hypot(P[i][0]-P[i-1][0],P[i][1]-P[i-1][1]));
    const tot=cum[cum.length-1];let z=cum.map(()=>0);
    if(ln.top){
      const ts=touchesGround(P[0]),te=touchesGround(P[P.length-1]);
      z=cum.map(d=>ln.top*Math.min(1,ts?.12+d/55:1,te?.12+(tot-d)/55:1));
    }
    for(let i=1;i<P.length;i++){
      const a=P[i-1],b=P[i];if(!hitBox([a,b]))continue;
      segs.push({a,b,za:z[i-1],zb:z[i],w:ln.w,cls:ln.cls,first:i===1,lid});
    }
  }
  // เส้นทาง + ความสูง (เกาะไปตามถนนที่ทิศเดียวกัน ถ้าขึ้นสะพานก็ลอยขึ้นตาม)
  const route=routeLL.map(L).map(p=>[p[0],p[1],0]);
  let prevZ=0;
  for(let i=0;i<route.length;i++){
    const p=route[i],a=route[Math.max(0,i-1)],b=route[Math.min(route.length-1,i+1)];
    let dx=b[0]-a[0],dy=b[1]-a[1];const dl=Math.hypot(dx,dy)||1;dx/=dl;dy/=dl;
    let best=null;
    for(const s of segs){
      const sx=s.b[0]-s.a[0],sy=s.b[1]-s.a[1],sl=Math.hypot(sx,sy);if(sl<.5)continue;
      if(Math.abs((sx*dx+sy*dy)/sl)<.8)continue;
      let t=((p[0]-s.a[0])*sx+(p[1]-s.a[1])*sy)/(sl*sl);t=Math.max(0,Math.min(1,t));
      const d=Math.hypot(s.a[0]+sx*t-p[0],s.a[1]+sy*t-p[1]);if(d>s.w/2+3)continue;
      const z=s.za+(s.zb-s.za)*t,score=Math.abs(z-prevZ)*3+d;
      if(!best||score<best.score)best={z,score};
    }
    p[2]=best?best.z:prevZ*.85;prevZ=p[2];
  }
  for(let r=0;r<2;r++)for(let i=1;i<route.length-1;i++)route[i][2]=(route[i-1][2]+route[i][2]*2+route[i+1][2])/4;
  // ตึก
  const blds=[],seen=new Set();
  for(const f of buildings||[]){
    const p=f.properties||{};
    for(const ring of ringsOf(f.geometry)){
      let pts=ring.map(L);if(pts.length<4)continue;pts.pop();
      let cx=0,cy=0;pts.forEach(q=>{cx+=q[0];cy+=q[1];});cx/=pts.length;cy/=pts.length;
      if(cx<-150||cx>150||cy<-30||cy>210)continue;
      const k=Math.round(cx)+','+Math.round(cy);if(seen.has(k))continue;seen.add(k);
      const h=Math.min(24,Math.max(4,+p.render_height||+p.height||8));
      blds.push({pts,h,c:[cx,cy]});
    }
  }
  return {segs,route,blds,L};
}

/* ---------- วาด ---------- */
function draw(cv,D,car){
  const dpr=Math.min(2,window.devicePixelRatio||1),W=cv.clientWidth,H=cv.clientHeight;
  if(!W||!H)return;
  if(cv.width!==Math.round(W*dpr)||cv.height!==Math.round(H*dpr)){cv.width=Math.round(W*dpr);cv.height=Math.round(H*dpr);}
  const g=cv.getContext('2d');g.setTransform(dpr,0,0,dpr,0,0);
  // กล้อง: อยู่ด้านหลังเหนือถนน มองลงไปที่ทางแยก
  const CY=-150,CZ=85,TY=6,th=Math.atan2(CZ,TY-CY),co=Math.cos(th),si=Math.sin(th);
  const F=Math.max(W,H*1.35)*.95,cx=W/2,cy=H*.46,NEAR=3;
  const dep=p=>(p[1]-CY)*co-(p[2]-CZ)*si;
  const prj=p=>{const d=dep(p);return [cx+F*p[0]/d,cy-F*((p[1]-CY)*si+(p[2]-CZ)*co)/d];};
  function clip(ps){const o=[];for(let i=0;i<ps.length;i++){const a=ps[i],b=ps[(i+1)%ps.length],da=dep(a),db=dep(b);
    if(da>=NEAR)o.push(a);if((da>=NEAR)!==(db>=NEAR)){const t=(NEAR-da)/(db-da);o.push([a[0]+(b[0]-a[0])*t,a[1]+(b[1]-a[1])*t,a[2]+(b[2]-a[2])*t]);}}return o;}
  function poly(ps,fill,stroke,lw){const c=clip(ps);if(c.length<3)return;g.beginPath();c.forEach((p,i)=>{const q=prj(p);i?g.lineTo(q[0],q[1]):g.moveTo(q[0],q[1]);});g.closePath();
    if(fill){g.fillStyle=fill;g.fill();}if(stroke){g.strokeStyle=stroke;g.lineWidth=lw||1;g.stroke();}}
  function band(a,b,za,zb,w,fill){const dx=b[0]-a[0],dy=b[1]-a[1],l=Math.hypot(dx,dy)||1,nx=-dy/l*w/2,ny=dx/l*w/2;
    poly([[a[0]+nx,a[1]+ny,za],[b[0]+nx,b[1]+ny,zb],[b[0]-nx,b[1]-ny,zb],[a[0]-nx,a[1]-ny,za]],fill);}
  function disc(p,z,r,fill){const ps=[];for(let i=0;i<10;i++){const a=i/10*Math.PI*2;ps.push([p[0]+Math.cos(a)*r,p[1]+Math.sin(a)*r,z]);}poly(ps,fill);}
  function seg(s,extra,fill,dz=0){band(s.a,s.b,s.za+dz,s.zb+dz,s.w+extra,fill);disc(s.b,s.zb+dz,(s.w+extra)/2,fill);if(s.first)disc(s.a,s.za+dz,(s.w+extra)/2,fill);}

  // ฟ้า + พื้น
  const hy=cy-F*si/co;
  let gr=g.createLinearGradient(0,0,0,Math.max(1,hy));gr.addColorStop(0,'#8ec1f0');gr.addColorStop(1,'#e4f0fb');
  g.fillStyle=gr;g.fillRect(0,0,W,Math.max(0,hy));
  gr=g.createLinearGradient(0,hy,0,H);gr.addColorStop(0,'#dfe5d6');gr.addColorStop(1,'#cfd8c3');
  g.fillStyle=gr;g.fillRect(0,Math.max(0,hy),W,H);

  const low=D.segs.filter(s=>Math.max(s.za,s.zb)<.6),high=D.segs.filter(s=>Math.max(s.za,s.zb)>=.6);
  // ถนนพื้นดิน: ขอบขาว แล้วผิวยางมะตอย
  low.forEach(s=>seg(s,2.4,'#f8fafc'));
  low.forEach(s=>seg(s,0,'#6f7884'));
  // เส้นแบ่งกลางถนนใหญ่
  g.setLineDash([6,7]);g.strokeStyle='rgba(255,255,255,.75)';g.lineWidth=1.4;
  low.forEach(s=>{if(s.w<9)return;let A=[s.a[0],s.a[1],.1],B=[s.b[0],s.b[1],.1];const da=dep(A),db=dep(B);if(da<NEAR&&db<NEAR)return;if(da<NEAR||db<NEAR){const t=(NEAR-da)/(db-da),C=[A[0]+(B[0]-A[0])*t,A[1]+(B[1]-A[1])*t,.1];if(da<NEAR)A=C;else B=C;}const a=prj(A),b=prj(B);g.beginPath();g.moveTo(a[0],a[1]);g.lineTo(b[0],b[1]);g.stroke();});
  g.setLineDash([]);
  // เงาใต้สะพาน
  high.forEach(s=>{const k=.55;band([s.a[0]+s.za*k,s.a[1]-s.za*k*.4],[s.b[0]+s.zb*k,s.b[1]-s.zb*k*.4],.05,.05,s.w+2,'rgba(30,41,59,.2)');});

  // เส้นทางช่วงที่อยู่บนพื้น
  const R=D.route,tipN=Math.max(2,R.length);
  const drawRoute=(lowPart)=>{
    for(let pass=0;pass<2;pass++)for(let i=1;i<R.length-2;i++){
      const a=R[i-1],b=R[i],isLow=Math.max(a[2],b[2])<.6;if(isLow!==lowPart)continue;
      const w=pass?5.6:8,col=pass?'#2f7bff':'#0b2f6b',z=.25;
      band(a,b,a[2]+z,b[2]+z,w,col);disc(b,b[2]+z,w/2,col);
    }
  };
  drawRoute(true);

  // วัตถุที่ต้องเรียงลำดับไกล→ใกล้: สะพาน เสา ตึก
  const objs=[];
  const groups=new Map();high.forEach(s=>{(groups.get(s.lid)||groups.set(s.lid,[]).get(s.lid)).push(s);});
  groups.forEach(gs=>{
    let d=0;gs.forEach(s=>d+=dep([(s.a[0]+s.b[0])/2,(s.a[1]+s.b[1])/2,(s.za+s.zb)/2]));d/=gs.length;
    objs.push({d,f:()=>{gs.forEach(s=>seg(s,0,'#8b95a3',-1.6));gs.forEach(s=>seg(s,2.4,'#f1f5f9'));gs.forEach(s=>seg(s,0,'#7a8491'));}});
    gs.forEach(s=>{const dx=s.b[0]-s.a[0],dy=s.b[1]-s.a[1],l=Math.hypot(dx,dy);
      for(let t=14;t<l;t+=30){const u=t/l,x=s.a[0]+dx*u,y=s.a[1]+dy*u,z=s.za+(s.zb-s.za)*u-1.6;if(z<2.5)continue;
        objs.push({d:dep([x,y,z/2])+.5,f:()=>poly([[x-1,y,0],[x+1,y,0],[x+1,y,z],[x-1,y,z]],'#a3acb8','rgba(100,110,125,.5)',.6)});}});
  });
  D.blds.forEach(b=>{
    objs.push({d:dep([b.c[0],b.c[1],b.h/2]),f:()=>{
      const P=b.pts,walls=[];
      for(let i=0;i<P.length;i++){const a=P[i],c=P[(i+1)%P.length];const nx=c[1]-a[1],ny=-(c[0]-a[0]),nl=Math.hypot(nx,ny)||1;
        const sh=.72+.22*Math.abs((nx*.6+ny*.8)/nl);
        walls.push({d:dep([(a[0]+c[0])/2,(a[1]+c[1])/2,b.h/2]),ps:[[a[0],a[1],0],[c[0],c[1],0],[c[0],c[1],b.h],[a[0],a[1],b.h]],col:`rgba(${Math.round(214*sh)},${Math.round(208*sh)},${Math.round(198*sh)},.82)`});}
      walls.sort((p,q)=>q.d-p.d).forEach(w=>poly(w.ps,w.col));
      poly(P.map(q=>[q[0],q[1],b.h]),'rgba(238,234,226,.88)','rgba(150,150,150,.35)',.6);
    }});
  });
  objs.sort((p,q)=>q.d-p.d).forEach(o=>o.f());

  // เส้นทางช่วงที่อยู่บนสะพาน + หัวลูกศร
  drawRoute(false);
  if(R.length>3){
    const e=R[R.length-2],p=R[Math.max(0,R.length-5)],dx=e[0]-p[0],dy=e[1]-p[1],l=Math.hypot(dx,dy)||1,ux=dx/l,uy=dy/l,z=e[2]+.4;
    const tip=[e[0]+ux*17,e[1]+uy*17,z],L1=[e[0]-uy*10,e[1]+ux*10,z],R1=[e[0]+uy*10,e[1]-ux*10,z];
    poly([tip,L1,R1],'#2f7bff','#fff',2);
  }
  // รถของเรา
  if(car&&car.p){
    const p=car.p,q=car.q||[p[0],p[1]+1];let dx=q[0]-p[0],dy=q[1]-p[1];const l=Math.hypot(dx,dy)||1;dx/=l;dy/=l;
    let z=0,bd=1e9;for(const r of R){const d=Math.hypot(r[0]-p[0],r[1]-p[1]);if(d<bd){bd=d;z=r[2];}}
    z+=.6;const s=5;
    const A=[p[0]+dx*s*1.3,p[1]+dy*s*1.3,z],B=[p[0]-dx*s-dy*s,p[1]-dy*s+dx*s,z],C=[p[0]-dx*s*.45,p[1]-dy*s*.45,z],E=[p[0]-dx*s+dy*s,p[1]-dy*s-dx*s,z];
    poly([A,B,C,E],'#ffffff','#0b2f6b',3);
  }
  // หมอกที่ขอบฟ้า
  gr=g.createLinearGradient(0,hy-4,0,hy+H*.2);gr.addColorStop(0,'rgba(228,240,251,1)');gr.addColorStop(1,'rgba(228,240,251,0)');
  g.fillStyle=gr;g.fillRect(0,hy-4,W,H*.2+4);
}

window.JV3D={build,draw,ROADW};
})();
