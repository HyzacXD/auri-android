package com.auri.camera.ui.intro

/** Everything in the opening is computed in these programs; there are no pictures. Units: half the shorter side of the screen. */
internal object LensShaders {
    /** Lamps. Out of focus they are scattered discs; in focus the marked ones (a.w = 1) are the points of the name. */
    const val LIGHT_VERTEX = """#version 300 es
layout(location=0) in vec2 q; layout(location=1) in vec4 a; layout(location=2) in vec4 b;
uniform vec2 uRes; uniform float uAper,uFocus,uTime,uFade,uWord; uniform vec2 uTilt;
out vec2 v; out vec3 col; out float px; out vec2 fld;
void main(){
  float isText=a.w;
  float f=smoothstep(0.,1.,clamp(uFocus*1.7-b.w*.7,0.,1.));
  float R=(.10+.17*b.w)*uAper*(1.-f)+mix(.007,.0085,f);
  vec2 wander=.03*vec2(sin(uTime*.5+a.z*40.),cos(uTime*.4+a.z*23.));
  vec2 h=fract(sin(vec2(a.z*91.7,a.z*47.3)+b.w*13.)*vec2(4375.5,2963.1))*2.-1.;
  vec2 loose=isText>.5?vec2(h.x*1.15,h.y*1.7-.15):a.xy;
  vec2 p=mix(loose+wander+uTilt*(.05+.12*b.w),a.xy,f);
  p=mix(p*mix(.72,1.,smoothstep(.4,1.,uAper)),p,f);
  float e=min(1.15,.0011/(R*R)+.13+.4*f*isText);
  e*=mix(isText>.5?smoothstep(.80,.84,a.z):1.,mix(.16,1.,isText),f)*uFade*(.86+.14*sin(uTime*(1.+2.*a.z)+a.z*90.));
  if(isText>.5)e*=1.-uWord;
  col=b.rgb*e; v=q*1.15; fld=p; px=R*min(uRes.x,uRes.y)*.5;
  vec2 s=(p+q*1.15*R)*min(uRes.x,uRes.y)/uRes;
  // Too dark to see: costs nothing
  gl_Position=e<.004?vec4(2.,2.,2.,1.):vec4(s,0.,1.);
}"""

    /** A blur disc in the shape of the opening, cut off by the barrel towards the edge of the picture. */
    const val LIGHT_FRAGMENT = """#version 300 es
precision highp float; in vec2 v; in vec3 col; in float px; in vec2 fld; out vec4 o; uniform float uAper;
float poly(vec2 p,float r){float a=atan(p.x,p.y),s=6.2831853/9.;float d=cos(floor(.5+a/s)*s-a)*length(p);return mix(d/cos(s*.5),length(p),r);}
void main(){
  float d=poly(v,smoothstep(.1,.95,uAper)),w=max(1.6/px,.012);
  float m=1.-smoothstep(1.-w,1.+w,d);
  m*=1.-smoothstep(1.-w,1.+w,length(v+fld*.24)-.12);
  float rim=smoothstep(.72,.98,d)*.55;
  float big=smoothstep(3.,14.,px);
  float body=mix(exp(-dot(v,v)*3.4)*1.3*smoothstep(1.12,.55,length(v)),(.72+rim+.012*sin(d*46.))*m,big);
  vec3 fringe=mix(vec3(1.),vec3(1.12,.95,1.1),smoothstep(.85,1.,d)*big);
  o=vec4(col*body*fringe,1.);
}"""

    const val QUAD_VERTEX = """#version 300 es
layout(location=0) in vec2 q; void main(){gl_Position=vec4(q,0.,1.);}"""

    /** The glow behind the lamps. */
    const val SKY_FRAGMENT = """#version 300 es
precision highp float; uniform vec2 uRes; uniform float uAper,uFade; out vec4 o;
void main(){vec2 p=(2.*gl_FragCoord.xy-uRes)/min(uRes.x,uRes.y);
 vec3 c=mix(vec3(.012,.014,.03),vec3(.10,.035,.022),smoothstep(1.4,-1.1,p.y))*(.25+1.1*uAper);
 c+=vec3(.16,.06,.02)*exp(-3.*abs(p.y+.55))*uAper; o=vec4(c*uFade+(fract(52.9829189*fract(dot(gl_FragCoord.xy,vec2(.06711056,.00583715))))-.5)/200.,1.);}"""

    /** The lens from the front: nine blades, barrel, turning ring, coated glass. */
    const val LENS_FRAGMENT = """#version 300 es
precision highp float; uniform vec2 uRes,uLight; uniform float uA,uRot,uZoom,uGlow,uFade; uniform sampler2D uNum; out vec4 o;
const float PI=3.14159265,N=9.,RB=.96,IN=.60;
float hash(float n){return fract(sin(n*127.1)*43758.5453);}
float noise(float x){float i=floor(x),f=fract(x);return mix(hash(i),hash(i+1.),f*f*(3.-2.*f));}
float spec(vec2 dir,float n){return pow(abs(dot(dir,normalize(uLight+vec2(1e-4)))),n);}
void main(){
  float unit=min(uRes.x,uRes.y)*.5*uZoom; vec2 p=(gl_FragCoord.xy-.5*uRes)/unit; float r=length(p),aa=1.3/unit;
  float an=atan(p.x,p.y);
  vec3 c=vec3(0.); float al=1.;
  if(r<IN+.02){
    float dist=RB-uA,turn=uRot*.42; float cover=0.; vec3 blade=vec3(0.); float inside=-9.;
    float best=-1.; float dk[9]; vec2 ck[9];
    for(int k=0;k<9;k++){float t=turn+float(k)*2.*PI/N;ck[k]=dist*vec2(sin(t),cos(t));dk[k]=length(p-ck[k])-RB;inside=max(inside,dk[k]);}
    cover=smoothstep(-aa,aa,inside);
    for(int k=0;k<9;k++){int n=(k+1)%9; if(dk[k]>-aa && dk[n]<=0.){
      vec2 g=normalize(p-ck[k]); float t=turn+float(k)*2.*PI/N; vec2 ax=vec2(sin(t+.9),cos(t+.9));
      float grain=noise(length(p-ax*1.15)*620.)*.5+noise(length(p-ax*1.15)*190.)*.5;
      vec2 fibre=normalize(p-ax*1.15);
      float s=spec(fibre,14.)*.55+spec(fibre,3.)*.13;
      vec3 metal=vec3(.030,.031,.036)+vec3(.30,.31,.35)*s*(.62+.5*grain);
      float bevel=exp(-pow((dk[k]-.004)/.0032,2.));
      metal+=vec3(.42,.40,.40)*bevel*(.18+.9*spec(g,2.));
      metal*=1.-.80*exp(-max(-dk[n],0.)*26.);                         // shadow of the blade above
      metal+=vec3(1.,.52,.20)*uGlow*exp(-inside*30.)*.55;            // light spilling round the edge
      metal*=mix(1.,.35,smoothstep(.30,IN,r));
      blade=metal; best=1.;
    }}
    c=blade; al=cover;
  }
  float wall=smoothstep(IN-aa,IN+aa,r);
  if(wall>0.){
    vec3 w=vec3(.012);
    vec2 n=p/max(r,1e-4); float facing=dot(n,normalize(uLight+vec2(1e-4)));
    // stepped inner barrel
    float st=(r-IN)/.055; if(st<1.){float ring=fract(st*4.);w=vec3(.02)+vec3(.13)*pow(max(-facing,0.),2.)*smoothstep(.0,.25,ring)*smoothstep(1.,.6,ring);w+=vec3(1.,.5,.2)*uGlow*.10*(1.-st);}
    else if(r<.985){
      // the turning ring: numbers, then knurling
      float a2=an+uRot; float cone=.34*pow(max(facing,0.),3.)+.10*pow(max(-facing,0.),2.);
      w=vec3(.034,.034,.038)+vec3(.62,.60,.58)*cone*.42*(.9+.1*noise(r*900.));
      float v=(r-.690)/.112; if(v>0.&&v<1.){// No jump where the angle wraps: it would pick the smallest mip level
        float u=a2/(2.*PI)+.5;vec4 t=textureGrad(uNum,vec2(u,1.-v),vec2(aa/(1.3*2.*PI*r),0.),vec2(0.,aa/(1.3*.112)));w=w*(1.-t.a)+t.rgb*(.62+cone);}
      if(r>.835){float k=fract(a2/(2.*PI)*110.);float ridge=smoothstep(.0,.18,k)*smoothstep(1.,.62,k);
        float slope=k<.4?1.:-1.;vec2 tn=vec2(n.y,-n.x)*slope;
        w=vec3(.012)+(vec3(.05)+vec3(.55,.53,.52)*pow(max(dot(normalize(n*.6+tn),normalize(uLight)),0.),2.)*.55)*ridge;
        w*=smoothstep(.835,.85,r)*smoothstep(.985,.965,r);}
      w*=smoothstep(.655,.668,r);
    } else {
      float d=r-.985; w=vec3(.026,.026,.029)*(1.-.75*exp(-d*22.))+vec3(.05)*max(facing,0.)*exp(-d*1.6);
      w+=(hash(dot(floor(gl_FragCoord.xy),vec2(1.,57.)))-.5)*.010;
    }
    // red index at the top, fixed to the body
    float id=length(p-vec2(0.,1.022)); w=mix(w,vec3(.92,.13,.08),smoothstep(.017+aa,.017-aa,id));
    c=mix(c,w,wall); al=max(al,wall);
  }
  // front element: coated reflections that move with the light
  float glass=1.-smoothstep(IN-.01,IN+.012,r); vec2 L=uLight*.5; vec3 g=vec3(0.);
  float a1=length(p-L*.62)-.30; g+=vec3(.42,.25,.85)*.30*smoothstep(.10,-.12,a1)*smoothstep(-.30,-.02,a1);
  float a3=length((p+L*.50)*vec2(1.,1.25))-.17; g+=vec3(.18,.75,.52)*.15*smoothstep(.05,-.05,a3)*smoothstep(-.17,.0,a3);
  float a4=length(p-L*.95); g+=vec3(.95,.92,1.)*.55*exp(-a4*a4*900.);
  g+=vec3(.55,.62,.95)*.22*smoothstep(.10,.0,abs(r-.545))*pow(max(dot(p/max(r,1e-4),normalize(uLight)),0.),5.);
  o=vec4((c*al+g*glass)*uFade+(fract(52.9829189*fract(dot(gl_FragCoord.xy,vec2(.06711056,.00583715))))-.5)/220.*al,al);
}"""

    const val WORD_VERTEX = """#version 300 es
layout(location=0) in vec2 q; uniform vec2 uRes; out vec2 uv;
void main(){uv=vec2(q.x*.5+.5,.5-q.y*.5);gl_Position=vec4(q*vec2(.9375,.375)*min(uRes.x,uRes.y)/uRes,0.,1.);}"""

    /** The name in clean letters, exactly over its lamps. */
    const val WORD_FRAGMENT = """#version 300 es
precision highp float; in vec2 uv; out vec4 o; uniform sampler2D uTex; uniform float uWord;
void main(){o=texture(uTex,uv)*uWord;}"""
}
