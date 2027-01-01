// Inert synthetic primary-thread window fixture; no product, user files,
// network, input, foreground activation, provider or model.
#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>
#include <cwchar>
#pragma comment(lib,"user32.lib")
static LRESULT CALLBACK on_window(HWND w,UINT msg,WPARAM wp,LPARAM lp){
 return DefWindowProcW(w,msg,wp,lp);
}
int WINAPI wWinMain(HINSTANCE instance,HINSTANCE,LPWSTR,int){
 wchar_t executable[32768]{};
 DWORD size=GetModuleFileNameW(nullptr,executable,DWORD(sizeof(executable)/sizeof(executable[0])));
 if(!size||size>=sizeof(executable)/sizeof(executable[0]))return 41;
 const wchar_t* name=wcsrchr(executable,L'\\');if(!name)return 42;++name;
 if(wcscmp(name,L"fixture-exit.exe")==0)return 23;
 if(wcscmp(name,L"fixture-window.exe")!=0)return 43;
 WNDCLASSW klass{};klass.lpfnWndProc=on_window;klass.hInstance=instance;klass.lpszClassName=L"SilentExecSyntheticQualificationOnly";
 if(!RegisterClassW(&klass))return 44;
 HWND window=CreateWindowExW(WS_EX_NOACTIVATE|WS_EX_TOOLWINDOW,klass.lpszClassName,L"SilentExec synthetic owned window",WS_OVERLAPPEDWINDOW,0,0,480,320,nullptr,nullptr,instance,nullptr);
 if(!window)return 45;
 ShowWindow(window,SW_SHOWNOACTIVATE);
 if(!IsWindowVisible(window)||GetAncestor(window,GA_ROOT)!=window)return 46;
 ULONGLONG start=GetTickCount64();
 MSG msg{};
 while(GetTickCount64()-start<60000){
  while(PeekMessageW(&msg,nullptr,0,0,PM_REMOVE)){
   if(msg.message==WM_QUIT)return 47;
   TranslateMessage(&msg);DispatchMessageW(&msg);
  }
  Sleep(25);
 }
 return 48;
}
