#include <windows.h>
#include <stdio.h>
int main(){BOOL w=0;IsWow64Process(GetCurrentProcess(),&w);for(int i=0;i<1000000;i++){printf("bits %d wow64 %d n %d\n",(int)sizeof(void*)*8,w,i);fflush(stdout);Sleep(300);}}