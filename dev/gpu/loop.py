import ctypes as C, sys, time, glob, os
cu=C.CDLL("libcuda.so.1"); rt=C.CDLL(sorted(glob.glob("/cu/lib/libnvrtc.so.*"))[0]); T=time.perf_counter
def ok(r,w):
    if r: raise RuntimeError(f"{w}: error {r}")
ok(cu.cuInit(0),"init"); d=C.c_int(); cu.cuDeviceGet(C.byref(d),0); ctx=C.c_void_p()
t=T(); ok(cu.cuCtxCreate_v2(C.byref(ctx),0,d),"ctx"); print("context ms %.0f"%((T()-t)*1e3))
def build(src,names):
    p=C.c_void_p(); ok(rt.nvrtcCreateProgram(C.byref(p),src.encode(),b"k.cu",0,None,None),"create"); o=(C.c_char_p*1)(b"--gpu-architecture=sm_86")
    r=rt.nvrtcCompileProgram(p,1,o); n=C.c_size_t(); rt.nvrtcGetProgramLogSize(p,C.byref(n)); b=C.create_string_buffer(n.value); rt.nvrtcGetProgramLog(p,b)
    if r: return b.value.decode()
    rt.nvrtcGetCUBINSize(p,C.byref(n)); b=C.create_string_buffer(n.value); rt.nvrtcGetCUBIN(p,b); m=C.c_void_p(); ok(cu.cuModuleLoadData(C.byref(m),b),"load")
    fs=[]
    for k in names: f=C.c_void_p(); ok(cu.cuModuleGetFunction(C.byref(f),m,k.encode()),k); fs.append(f)
    return fs
print("compile error reported:",build('extern "C" __global__ void a(){ int x = y; }',[]).strip().splitlines()[0])
t=T(); nop,heavy,bad=build('''extern "C" __global__ void nop(float*a){}
extern "C" __global__ void heavy(float*a){int i=blockIdx.x*blockDim.x+threadIdx.x; float v=a[i]; for(int k=0;k<20000;k++) v=v*0.999f+0.5f; a[i]=v;}
extern "C" __global__ void bad(float*a){ *(volatile float*)(0x10ull+threadIdx.x)=1; }''',["nop","heavy","bad"]); print("compile ms %.0f"%((T()-t)*1e3))
N=1<<22; P=C.c_ulonglong(); ok(cu.cuMemAlloc_v2(C.byref(P),C.c_size_t(N*4)),"alloc"); cu.cuMemsetD32_v2(P,0,C.c_size_t(N)); a=(C.c_void_p*1)(C.cast(C.pointer(P),C.c_void_p))
def run(f,g,b): return cu.cuLaunchKernel(f,g,1,1,b,1,1,0,None,a,None)
run(nop,1,1); cu.cuCtxSynchronize(); t=T()
for _ in range(20000): run(nop,1,1); cu.cuCtxSynchronize()
print("launch+wait us %.1f"%((T()-t)/20000*1e6))
run(heavy,N//256,256); cu.cuCtxSynchronize(); t=T(); 
for _ in range(10): run(heavy,N//256,256)
ok(cu.cuCtxSynchronize(),"sync"); print("heavy kernel ms %.2f"%((T()-t)/10*1e3))
h=C.create_string_buffer(N*4); best=min((lambda t:(cu.cuMemcpyDtoH_v2(h,P,C.c_size_t(N*4)),T()-t)[1])(T()) for _ in range(20)); print("copy back GB/s %.1f"%(N*4/best/1e9), "value", C.cast(h,C.POINTER(C.c_float))[5])
run(bad,1,32); print("bad kernel ->", cu.cuCtxSynchronize())
