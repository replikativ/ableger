#include <stdio.h>
#include <dlfcn.h>
typedef unsigned long long P; static const char*ptx=".version 7.0\n.target sm_70\n.address_size 64\n.visible .entry sq(.param .u64 p){.reg .u64 %a,%b;.reg .u32 %i,%v;ld.param.u64 %a,[p];mov.u32 %i,%tid.x;mul.wide.u32 %b,%i,4;add.u64 %a,%a,%b;mul.lo.u32 %v,%i,%i;st.global.u32 [%a],%v;ret;}";
#define F(n) ((int(*)())dlsym(h,n))
#define C(x) do{int r=x;printf("%s -> %d\n",#x,r);if(r)return 1;}while(0)
int main(){void*h=dlopen("libcuda.so.1",2);if(!h){puts(dlerror());return 2;}int d;void*c,*m,*f;P p;unsigned o[8]={0};char n[99];
C(F("cuInit")(0));C(F("cuDeviceGet")(&d,0));C(F("cuDeviceGetName")(n,99,d));puts(n);C(F("cuCtxCreate_v2")(&c,0,d));C(F("cuMemAlloc_v2")(&p,(size_t)4096));C(F("cuModuleLoadData")(&m,ptx));C(F("cuModuleGetFunction")(&f,m,"sq"));void*a[]={&p};
C(((int(*)(void*,int,int,int,int,int,int,int,void*,void**,void**))dlsym(h,"cuLaunchKernel"))(f,1,1,1,8,1,1,0,0,a,0));C(F("cuCtxSynchronize")());C(F("cuMemcpyDtoH_v2")(o,p,(size_t)32));for(int i=0;i<8;i++)printf("%u ",o[i]);puts("");return 0;}
