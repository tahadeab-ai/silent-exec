// Qualification-only native WebView2 fixed receipt supervisor; no UIA/CDP/input/model.
#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>
#include <bcrypt.h>
#include <algorithm>
#include <regex>
#include <array>
#include <atomic>
#include <chrono>
#include <cstring>
#include <cstdint>
#include <filesystem>
#include <iostream>
#include <map>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>
#pragma comment(lib,"user32.lib")
#pragma comment(lib,"bcrypt.lib")
#pragma comment(lib,"advapi32.lib")
namespace fs=std::filesystem;
using namespace std::chrono;
static void req(bool ok){if(!ok)throw std::runtime_error("Boundary HOLD");}
static void mark(const char* s){std::cout<<"SILENTEXEC_NATIVE_WEBVIEW2_"<<s<<std::endl;}
struct Handle {
 HANDLE v=nullptr;
 Handle()=default; explicit Handle(HANDLE h):v(h){req(h&&h!=INVALID_HANDLE_VALUE);}
 Handle(const Handle&)=delete; Handle& operator=(const Handle&)=delete;
 Handle(Handle&& other) noexcept:v(other.v){other.v=nullptr;}
 Handle& operator=(Handle&& other) noexcept {if(this!=&other){if(v)CloseHandle(v);v=other.v;other.v=nullptr;}return *this;}
 ~Handle(){if(v)CloseHandle(v);}
 HANDLE get()const{return v;}
};
static bool same_path(const std::wstring&a,const std::wstring&b){
 return CompareStringOrdinal(a.c_str(),-1,b.c_str(),-1,TRUE)==CSTR_EQUAL;
}
static std::wstring env(const wchar_t* k){
 DWORD n=GetEnvironmentVariableW(k,nullptr,0);req(n>1&&n<32768);
 std::wstring v(n,L'\0');DWORD actual=GetEnvironmentVariableW(k,v.data(),n);
 req(actual==n-1);v.resize(actual);return v;
}
static void no_reparse(const fs::path&p,bool dir){
 DWORD a=GetFileAttributesW(p.c_str());req(a!=INVALID_FILE_ATTRIBUTES&&!(a&FILE_ATTRIBUTE_REPARSE_POINT));
 req(bool(a&FILE_ATTRIBUTE_DIRECTORY)==dir);
}
static void ancestors(const fs::path&p){
 req(p.is_absolute()&&p.lexically_normal()==p);
 for(auto q=p;!q.empty();q=q.parent_path()){
  no_reparse(q,true);if(q==q.root_path())break;
 }
}
static std::wstring final_path(HANDLE h){
 std::wstring v(32768,L'\0');DWORD n=GetFinalPathNameByHandleW(h,v.data(),DWORD(v.size()),FILE_NAME_NORMALIZED|VOLUME_NAME_DOS);
 req(n>4&&n<v.size());v.resize(n);req(v.rfind(L"\\\\?\\",0)==0&&v.rfind(L"\\\\?\\UNC\\",0)!=0);return v.substr(4);
}
static std::wstring process_path(HANDLE h){
 std::wstring v(32768,L'\0');DWORD n=DWORD(v.size());req(QueryFullProcessImageNameW(h,0,v.data(),&n)&&n>0&&n<v.size());v.resize(n);return v;
}
struct FileProof { FILE_ID_INFO id{};LARGE_INTEGER size{};DWORD links=0;std::array<unsigned char,32> sha{}; };
static bool same_id(const FILE_ID_INFO&a,const FILE_ID_INFO&b){
 return a.VolumeSerialNumber==b.VolumeSerialNumber&&!memcmp(a.FileId.Identifier,b.FileId.Identifier,16);
}
static bool same_proof(const FileProof&a,const FileProof&b){
 return same_id(a.id,b.id)&&a.size.QuadPart==b.size.QuadPart&&a.links==b.links&&a.sha==b.sha;
}
static FileProof file_proof(HANDLE h,const fs::path&p,bool single=true,bool sourceTrace=false){
 FILE_ATTRIBUTE_TAG_INFO tag{};BY_HANDLE_FILE_INFORMATION info{};FileProof proof{};
 if(sourceTrace)mark("SOURCE_REGULAR_BEGIN");
 req(GetFileInformationByHandleEx(h,FileAttributeTagInfo,&tag,sizeof(tag))&&!(tag.FileAttributes&(FILE_ATTRIBUTE_REPARSE_POINT|FILE_ATTRIBUTE_DIRECTORY)));
 if(sourceTrace)mark("SOURCE_REGULAR_PASS");
 req(GetFileInformationByHandle(h,&info)&&info.nNumberOfLinks>=1&&(!single||info.nNumberOfLinks==1));
 proof.links=info.nNumberOfLinks;
 if(sourceTrace)mark(proof.links==1?"SOURCE_LINK_SINGLE":"SOURCE_LINK_MULTIPLE_READ_ONLY");
 req(GetFileInformationByHandleEx(h,FileIdInfo,&proof.id,sizeof(proof.id)));
 if(sourceTrace)mark("SOURCE_FILE_ID_PASS");
 req(GetFileSizeEx(h,&proof.size)&&proof.size.QuadPart>0&&proof.size.QuadPart<=1024LL*1024*1024);
 if(sourceTrace)mark("SOURCE_SIZE_PASS");
 req(same_path(final_path(h),p.wstring()));
 if(sourceTrace)mark("SOURCE_PATH_PASS");
 LARGE_INTEGER zero{};req(SetFilePointerEx(h,zero,nullptr,FILE_BEGIN));
 if(sourceTrace)mark("SOURCE_HASH_BEGIN");
 BCRYPT_ALG_HANDLE alg=nullptr;BCRYPT_HASH_HANDLE hash=nullptr;DWORD length=0,bytes=0;
 // Keep the object backing buffer alive even on a failed hash operation.
 std::vector<unsigned char> obj,buf(65536);
 req(BCryptOpenAlgorithmProvider(&alg,BCRYPT_SHA256_ALGORITHM,nullptr,0)>=0);
 try {
  req(BCryptGetProperty(alg,BCRYPT_OBJECT_LENGTH,reinterpret_cast<PUCHAR>(&length),sizeof(length),&bytes,0)>=0&&bytes==sizeof(length)&&length>0&&length<=65536);
  obj.resize(length);
  req(BCryptCreateHash(alg,&hash,obj.data(),length,nullptr,0,0)>=0);
  LONGLONG total=0;auto deadline=steady_clock::now()+seconds(45);
  for(;;){req(steady_clock::now()<deadline);DWORD n=0;req(ReadFile(h,buf.data(),DWORD(buf.size()),&n,nullptr));if(!n)break;
   total+=n;req(total<=proof.size.QuadPart);req(BCryptHashData(hash,buf.data(),n,0)>=0);}
  req(total==proof.size.QuadPart&&BCryptFinishHash(hash,proof.sha.data(),DWORD(proof.sha.size()),0)>=0);
  auto destroyed=BCryptDestroyHash(hash);hash=nullptr;req(destroyed>=0);
 }catch(...){if(hash)BCryptDestroyHash(hash);BCryptCloseAlgorithmProvider(alg,0);throw;}
 req(BCryptCloseAlgorithmProvider(alg,0)>=0);
 if(sourceTrace)mark("SOURCE_HASH_PASS");
 return proof;
}
static std::wstring hex(const std::array<unsigned char,32>&s){
 const wchar_t* d=L"0123456789abcdef";std::wstring out;for(auto v:s){out+=d[v>>4];out+=d[v&15];}return out;
}
static Handle open_file(const fs::path&p){
 no_reparse(p,false);return Handle(CreateFileW(p.c_str(),GENERIC_READ,FILE_SHARE_READ,nullptr,OPEN_EXISTING,FILE_FLAG_OPEN_REPARSE_POINT,nullptr));
}
static void new_dir(const fs::path&p){req(CreateDirectoryW(p.c_str(),nullptr));no_reparse(p,true);}
static FileProof copy_staged(HANDLE source,const fs::path&sourcePath,const FileProof&original,const fs::path&destination){
 mark("STAGE_CREATE_BEGIN");
 // Original is a held read-only build artifact, possibly a Cargo hard link.
 // Only a fresh single-link private copy can ever become an executable image.
 Handle file(CreateFileW(destination.c_str(),GENERIC_READ|GENERIC_WRITE,0,nullptr,CREATE_NEW,FILE_ATTRIBUTE_NORMAL|FILE_FLAG_OPEN_REPARSE_POINT,nullptr));
 FILE_ATTRIBUTE_TAG_INFO tag{};BY_HANDLE_FILE_INFORMATION info{};FILE_ID_INFO created{};LARGE_INTEGER initial{};
 req(GetFileInformationByHandleEx(file.get(),FileAttributeTagInfo,&tag,sizeof(tag))&&!(tag.FileAttributes&(FILE_ATTRIBUTE_REPARSE_POINT|FILE_ATTRIBUTE_DIRECTORY)));
 req(GetFileInformationByHandle(file.get(),&info)&&info.nNumberOfLinks==1);
 req(GetFileInformationByHandleEx(file.get(),FileIdInfo,&created,sizeof(created))&&!same_id(created,original.id)&&GetFileSizeEx(file.get(),&initial)&&initial.QuadPart==0);
 req(same_path(final_path(file.get()),destination.wstring()));mark("STAGE_CREATE_SINGLE_LINK_PASS");
 LARGE_INTEGER zero{};req(SetFilePointerEx(source,zero,nullptr,FILE_BEGIN));
 std::vector<unsigned char> buf(65536);LONGLONG total=0;auto deadline=steady_clock::now()+seconds(45);mark("STAGE_COPY_BEGIN");
 for(;;){req(steady_clock::now()<deadline);DWORD n=0;req(ReadFile(source,buf.data(),DWORD(buf.size()),&n,nullptr));if(!n)break;
  total+=n;req(total<=original.size.QuadPart);DWORD written=0;req(WriteFile(file.get(),buf.data(),n,&written,nullptr)&&written==n);}
 req(total==original.size.QuadPart&&FlushFileBuffers(file.get()));mark("STAGE_COPY_FLUSH_PASS");
 auto staged=file_proof(file.get(),destination);
 req(same_id(created,staged.id)&&staged.links==1&&staged.size.QuadPart==original.size.QuadPart&&staged.sha==original.sha);
 req(same_proof(original,file_proof(source,sourcePath,false)));mark("STAGE_CREATION_HANDLE_HASH_SOURCE_REPROOF_PASS");
 // Close the exact creation handle before independently re-opening read-only.
 // FileID/hash/link/name must then match; no path overwrite or cleanup fallback.
 return staged;
}
static void seed(const fs::path&p,const char* data){
 Handle h(CreateFileW(p.c_str(),GENERIC_WRITE,0,nullptr,CREATE_NEW,FILE_ATTRIBUTE_NORMAL|FILE_FLAG_OPEN_REPARSE_POINT,nullptr));
 DWORD n=DWORD(strlen(data)),written=0;req(WriteFile(h.get(),data,n,&written,nullptr)&&written==n&&FlushFileBuffers(h.get()));
}
static fs::path machine_runtime(){
 wchar_t v[128]{};DWORD size=sizeof(v);
 req(RegGetValueW(HKEY_LOCAL_MACHINE,L"SOFTWARE\\WOW6432Node\\Microsoft\\EdgeUpdate\\Clients\\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}",L"pv",RRF_RT_REG_SZ,nullptr,v,&size)==ERROR_SUCCESS);
 std::wstring version(v);req(!version.empty()&&version!=L"0.0.0.0"&&std::count(version.begin(),version.end(),L'.')==3&&std::all_of(version.begin(),version.end(),[](wchar_t c){return c==L'.'||(c>=L'0'&&c<=L'9');}));
 fs::path p=fs::path(env(L"ProgramFiles(x86)"))/L"Microsoft"/L"EdgeWebView"/L"Application"/version/L"msedgewebview2.exe";
 ancestors(p.parent_path());no_reparse(p,false);return p;
}
static void interactive(){
 USEROBJECTFLAGS flags{};DWORD size=0;HWINSTA s=GetProcessWindowStation();
 req(s&&GetUserObjectInformationW(s,UOI_FLAGS,&flags,sizeof(flags),&size)&&(flags.dwFlags&WSF_VISIBLE));
 HDESK desk=OpenInputDesktop(0,FALSE,DESKTOP_READOBJECTS);req(desk&&CloseDesktop(desk));
}
static std::vector<wchar_t> child_env(const fs::path&r){
 auto system=env(L"SystemRoot");fs::path sys(system);std::wstring sys32=(sys/L"System32").wstring();
 std::map<std::wstring,std::wstring> e{{L"APPDATA",(r/L"roaming").wstring()},{L"COMSPEC",(sys/L"System32"/L"cmd.exe").wstring()},
 {L"HOME",(r/L"home").wstring()},{L"LOCALAPPDATA",(r/L"local").wstring()},{L"PATH",sys32+L";"+system},
 {L"ProgramFiles",env(L"ProgramFiles")},{L"ProgramFiles(x86)",env(L"ProgramFiles(x86)")},{L"SystemDrive",sys.root_name().wstring()},
 {L"SystemRoot",system},{L"TEMP",(r/L"temp").wstring()},{L"TMP",(r/L"temp").wstring()},{L"USERPROFILE",(r/L"home").wstring()},
 {L"WEBVIEW2_USER_DATA_FOLDER",(r/L"wv").wstring()},{L"WINDIR",system}};
 std::vector<std::pair<std::wstring,std::wstring>> sorted(e.begin(),e.end());std::sort(sorted.begin(),sorted.end(),[](auto&a,auto&b){return CompareStringOrdinal(a.first.c_str(),-1,b.first.c_str(),-1,TRUE)==CSTR_LESS_THAN;});
 std::vector<wchar_t> block;for(auto&[k,v]:sorted){req(v.find(L'\0')==std::wstring::npos);auto line=k+L"="+v;block.insert(block.end(),line.begin(),line.end());block.push_back(0);}block.push_back(0);return block;
}
struct Owner{
 Handle job,process,thread;DWORD pid=0,tid=0;bool assigned=false,cleaned=false,cleanup_reported=false;mutable std::atomic<int> drainState{0};
 bool member(HANDLE h)const{BOOL yes=FALSE;return h&&IsProcessInJob(h,job.get(),&yes)&&yes&&WaitForSingleObject(h,0)==WAIT_TIMEOUT;}
 void start(const fs::path&exe,const fs::path&root){
  job=Handle(CreateJobObjectW(nullptr,nullptr));JOBOBJECT_EXTENDED_LIMIT_INFORMATION limits{};
  limits.BasicLimitInformation.LimitFlags=JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE|JOB_OBJECT_LIMIT_ACTIVE_PROCESS|JOB_OBJECT_LIMIT_JOB_MEMORY;
  limits.BasicLimitInformation.ActiveProcessLimit=32;limits.JobMemoryLimit=3ULL*1024*1024*1024;
  req(SetInformationJobObject(job.get(),JobObjectExtendedLimitInformation,&limits,sizeof(limits)));
  auto block=child_env(root);auto line=L"\""+exe.wstring()+L"\"";std::vector<wchar_t> cmd(line.begin(),line.end());cmd.push_back(0);
  STARTUPINFOW si{};si.cb=sizeof(si);PROCESS_INFORMATION pi{};
  req(CreateProcessW(exe.c_str(),cmd.data(),nullptr,nullptr,FALSE,CREATE_SUSPENDED|CREATE_UNICODE_ENVIRONMENT|CREATE_NO_WINDOW,block.data(),(root/L"work").c_str(),&si,&pi));
  process=Handle(pi.hProcess);thread=Handle(pi.hThread);pid=pi.dwProcessId;tid=pi.dwThreadId;
  req(pid&&tid&&GetProcessId(process.get())==pid&&same_path(process_path(process.get()),exe.wstring()));
  req(AssignProcessToJobObject(job.get(),process.get()));assigned=true;req(member(process.get()));
 }
 void resume(){req(assigned&&member(process.get())&&ResumeThread(thread.get())==1);}
 DWORD active()const{JOBOBJECT_BASIC_ACCOUNTING_INFORMATION v{};req(QueryInformationJobObject(job.get(),JobObjectBasicAccountingInformation,&v,sizeof(v),nullptr));return v.ActiveProcesses;}
 // Explicit bounded owned-Job drain, also safe when the primary exited
 // before finding a window. The watchdog may use it without mutating state.
 bool drain_job()const noexcept{
  if(!assigned||!job.get()||!process.get())return false;
  int fresh=0;
  if(!drainState.compare_exchange_strong(fresh,1)){
   // No second disposition/termination attempt from main or watchdog.
   auto limit=steady_clock::now()+seconds(31);
   while(drainState.load()==1&&steady_clock::now()<limit)Sleep(25);
   return drainState.load()==2;
  }
  bool success=false;
  if(TerminateJobObject(job.get(),1)&&WaitForSingleObject(process.get(),15000)==WAIT_OBJECT_0){
   auto deadline=steady_clock::now()+seconds(15);
   do{JOBOBJECT_BASIC_ACCOUNTING_INFORMATION v{};
    if(!QueryInformationJobObject(job.get(),JobObjectBasicAccountingInformation,&v,sizeof(v),nullptr))break;
    if(v.ActiveProcesses==0){success=true;break;}
    Sleep(25);
   }while(steady_clock::now()<deadline);
  }
  drainState.store(success?2:3);return success;
 }
 void finish(){req(drain_job());cleaned=true;}
 void drain_failure()noexcept{
  if(cleaned||cleanup_reported||!process.get())return;
  cleanup_reported=true;
  if(assigned){cleaned=drain_job();mark(cleaned?"OWNED_JOB_FAILURE_DRAIN_PASS":"OWNED_JOB_FAILURE_DRAIN_HOLD");}
  else{
   cleaned=TerminateProcess(process.get(),1)&&WaitForSingleObject(process.get(),15000)==WAIT_OBJECT_0;
   mark(cleaned?"OWNED_SUSPENDED_PRIMARY_EXIT_PASS":"OWNED_SUSPENDED_PRIMARY_EXIT_HOLD");
  }
 }
 ~Owner(){if(!cleaned&&process.get())drain_failure();}
};
struct Watchdog{
 Handle stop;std::thread worker;
 explicit Watchdog(Owner&owner):stop(CreateEventW(nullptr,TRUE,FALSE,nullptr)),worker([&owner,this]{
  if(WaitForSingleObject(stop.get(),45000)!=WAIT_OBJECT_0){
   mark("HOLD_WATCHDOG");mark(owner.drain_job()?"OWNED_JOB_WATCHDOG_DRAIN_PASS":"OWNED_JOB_WATCHDOG_DRAIN_HOLD");ExitProcess(1);
  }
 }){}
 ~Watchdog(){SetEvent(stop.get());if(worker.joinable())worker.join();}
};
struct WindowSearch{DWORD pid,tid;std::vector<HWND> matches;unsigned count=0;bool invalid=false;};
static BOOL CALLBACK win_enum(HWND w,LPARAM p){
 auto& s=*reinterpret_cast<WindowSearch*>(p);if(++s.count>16){s.invalid=true;return FALSE;}
 DWORD pid=0;DWORD tid=GetWindowThreadProcessId(w,&pid);if(pid!=s.pid||tid!=s.tid){s.invalid=true;return FALSE;}
 if(IsWindowVisible(w)&&GetAncestor(w,GA_ROOT)==w)s.matches.push_back(w);
 return TRUE;
}
static void prove_window(const Owner&o,HWND w,const fs::path&exe){
 req(o.member(o.process.get())&&same_path(process_path(o.process.get()),exe.wstring())&&IsWindow(w)&&IsWindowVisible(w)&&GetAncestor(w,GA_ROOT)==w);
 DWORD pid=0;req(GetWindowThreadProcessId(w,&pid)==o.tid&&pid==o.pid);
}
static void prove_unique_window(const Owner&o,HWND w,const fs::path&exe){
 prove_window(o,w,exe);
 WindowSearch s{o.pid,o.tid};BOOL enumerated=EnumThreadWindows(o.tid,win_enum,reinterpret_cast<LPARAM>(&s));
 req(enumerated&&!s.invalid&&s.matches.size()==1&&s.matches[0]==w);
 prove_window(o,w,exe);
}
enum class WindowFailure {PrimaryExited,MemberQuery,InvalidEnumeration,Ambiguous,RootReproof,Deadline};
[[noreturn]] static void window_hold(WindowFailure failure){
 switch(failure){
  case WindowFailure::PrimaryExited:mark("WINDOW_PRIMARY_EXITED");break;
  case WindowFailure::MemberQuery:mark("WINDOW_MEMBER_QUERY_HOLD");break;
  case WindowFailure::InvalidEnumeration:mark("WINDOW_ENUM_INVALID");break;
  case WindowFailure::Ambiguous:mark("WINDOW_ENUM_AMBIGUOUS");break;
  case WindowFailure::RootReproof:mark("WINDOW_ROOT_REPROOF_HOLD");break;
  case WindowFailure::Deadline:mark("WINDOW_DEADLINE");break;
 }
 throw failure;
}
static void window_member(const Owner&o){
 // The exact retained primary process handle distinguishes a genuine exit
 // from failed membership/Wait queries; never inspect unrelated processes.
 DWORD wait=WaitForSingleObject(o.process.get(),0);
 if(wait==WAIT_OBJECT_0)window_hold(WindowFailure::PrimaryExited);
 if(wait!=WAIT_TIMEOUT)window_hold(WindowFailure::MemberQuery);
 if(!o.member(o.process.get())){
  if(WaitForSingleObject(o.process.get(),0)==WAIT_OBJECT_0)window_hold(WindowFailure::PrimaryExited);
  window_hold(WindowFailure::MemberQuery);
 }
}
static HWND find_window(const Owner&o,const fs::path&exe){
 auto deadline=steady_clock::now()+seconds(30);
 while(steady_clock::now()<deadline){
  window_member(o);WindowSearch s{o.pid,o.tid};
  BOOL enumerated=EnumThreadWindows(o.tid,win_enum,reinterpret_cast<LPARAM>(&s));
  if(s.invalid)window_hold(WindowFailure::InvalidEnumeration);
  if(s.matches.size()>1)window_hold(WindowFailure::Ambiguous);
  if(s.matches.size()==1){
   if(!enumerated)window_hold(WindowFailure::InvalidEnumeration);
   window_member(o);
   try{prove_window(o,s.matches[0],exe);}catch(...){window_member(o);window_hold(WindowFailure::RootReproof);}
   return s.matches[0];
  }
  // FALSE with zero results is pending only while the retained owner is
  // proven live. No partial successful enumeration is accepted.
  window_member(o);Sleep(50);
 }
 window_hold(WindowFailure::Deadline);
}
// Open only the fixed private child-created receipt, never a global scan.
// A sharing violation is pending while the exact owner remains live.
static Handle wait_receipt(const Owner&o,HWND hwnd,const fs::path&exe,const fs::path&path){
 auto deadline=steady_clock::now()+seconds(20);
 while(steady_clock::now()<deadline){
  prove_window(o,hwnd,exe);
  HANDLE h=CreateFileW(path.c_str(),GENERIC_READ,FILE_SHARE_READ,nullptr,OPEN_EXISTING,FILE_FLAG_OPEN_REPARSE_POINT,nullptr);
  if(h!=INVALID_HANDLE_VALUE)return Handle(h);
  DWORD err=GetLastError();req(err==ERROR_FILE_NOT_FOUND||err==ERROR_SHARING_VIOLATION);
  Sleep(25);
 }
 throw std::runtime_error("Native receipt deadline HOLD");
}
static std::string read_fixed_receipt(HANDLE h,const FileProof&proof){
 req(proof.size.QuadPart>0&&proof.size.QuadPart<=512);
 LARGE_INTEGER zero{};req(SetFilePointerEx(h,zero,nullptr,FILE_BEGIN));
 std::string raw(size_t(proof.size.QuadPart),'\0');DWORD n=0;
 req(ReadFile(h,raw.data(),DWORD(raw.size()),&n,nullptr)&&n==raw.size());
 char extra=0;DWORD tail=1;req(ReadFile(h,&extra,1,&tail,nullptr)&&tail==0);
 return raw;
}
struct ReadyReceipt{
 DWORD app,browser;std::uintptr_t hwnd;bool nativeFocus,documentFocus;
 unsigned width,height,nativeWidth,nativeHeight;
};
static ReadyReceipt decode_ready(const std::string&raw){
 static const std::regex pattern(R"(SILENTEXEC_NATIVE_WEBVIEW2_READY_V1 app=([1-9][0-9]{0,9}) browser=([1-9][0-9]{0,9}) hwnd=([1-9][0-9]{0,19}) epoch=1 native_focus=([01]) document_focus=([01]) width=([1-9][0-9]{0,4}) height=([1-9][0-9]{0,4}) native_width=([1-9][0-9]{0,4}) native_height=([1-9][0-9]{0,4})\n)");
 std::smatch m;req(std::regex_match(raw,m,pattern)&&m.size()==10);
 auto app=std::stoull(m[1]),browser=std::stoull(m[2]),hwnd=std::stoull(m[3]);
 req(app<=MAXDWORD&&browser<=MAXDWORD&&app!=browser&&hwnd<=UINTPTR_MAX);
 auto w=std::stoul(m[6]),h=std::stoul(m[7]),nw=std::stoul(m[8]),nh=std::stoul(m[9]);
 req(w>=1&&w<=16384&&h>=1&&h<=16384&&nw>=1&&nw<=16384&&nh>=1&&nh<=16384);
 return {DWORD(app),DWORD(browser),std::uintptr_t(hwnd),m[4]=="1",m[5]=="1",unsigned(w),unsigned(h),unsigned(nw),unsigned(nh)};
}
static void prove_browser(const Owner&o,HANDLE browser,DWORD pid,const fs::path&runtime){
 req(GetProcessId(browser)==pid&&o.member(browser)&&same_path(process_path(browser),runtime.wstring()));
}
static void prove_job_pid_pair(const Owner&o,DWORD browser){
 struct List{DWORD assigned,count;ULONG_PTR ids[32];} list{};
 req(QueryInformationJobObject(o.job.get(),JobObjectBasicProcessIdList,&list,sizeof(list),nullptr));
 req(list.count>=2&&list.count<=32&&list.assigned==list.count);
 std::vector<DWORD> pids;for(DWORD i=0;i<list.count;++i){req(list.ids[i]>0&&list.ids[i]<=MAXDWORD);pids.push_back(DWORD(list.ids[i]));}
 std::sort(pids.begin(),pids.end());req(std::adjacent_find(pids.begin(),pids.end())==pids.end()&&
  std::binary_search(pids.begin(),pids.end(),o.pid)&&std::binary_search(pids.begin(),pids.end(),browser));
}
struct NativeEvidence {Handle receipt,browser;FileProof proof;ReadyReceipt ready;};
static NativeEvidence inspect_native(const Owner&o,HWND hwnd,const fs::path&exe,const fs::path&runtime,const fs::path&receiptPath){
 auto receipt=wait_receipt(o,hwnd,exe,receiptPath);
 LARGE_INTEGER initial{};req(GetFileSizeEx(receipt.get(),&initial)&&initial.QuadPart>0&&initial.QuadPart<=512);
 auto proof=file_proof(receipt.get(),receiptPath);req(proof.size.QuadPart==initial.QuadPart);
 auto ready=decode_ready(read_fixed_receipt(receipt.get(),proof));
 req(ready.app==o.pid&&ready.hwnd==reinterpret_cast<std::uintptr_t>(hwnd));
 // The PID is the actual controller-derived browser ID; only query/synchronize
 // access, exact existing Job membership, no assignment or foreign termination.
 Handle browser(OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION|SYNCHRONIZE,FALSE,ready.browser));
 prove_browser(o,browser.get(),ready.browser,runtime);
 prove_unique_window(o,hwnd,exe);req(!IsIconic(hwnd));RECT client{};
 req(GetClientRect(hwnd,&client)&&client.right>client.left&&client.bottom>client.top);
 prove_job_pid_pair(o,ready.browser);
 prove_browser(o,browser.get(),ready.browser,runtime);
 req(same_proof(proof,file_proof(receipt.get(),receiptPath)));
 prove_unique_window(o,hwnd,exe);req(!IsIconic(hwnd));
 // Focus is an observation, not action or claim of keyboard acceptance.
 std::cout<<"SILENTEXEC_NATIVE_WEBVIEW2_FIXED_FOCUS native="<<ready.nativeFocus
  <<" document="<<ready.documentFocus<<" parent="<<(GetForegroundWindow()==hwnd)<<std::endl;
 mark("OWNED_BROWSER_EXACT_JOB_AND_WINDOW_RECEIPT_PASS");
 return {std::move(receipt),std::move(browser),proof,ready};
}
static int run(int argc,wchar_t**argv){
 req(argc==4&&env(L"GITHUB_ACTIONS")==L"true"&&env(L"RUNNER_ENVIRONMENT")==L"github-hosted");
 fs::path exe=argv[1],root=argv[2];std::wstring expected=argv[3];req(expected.size()==64&&std::all_of(expected.begin(),expected.end(),[](wchar_t c){return(c>=L'0'&&c<=L'9')||(c>=L'a'&&c<=L'f');}));
 req(exe.is_absolute()&&exe.filename()==L"silent-exec-desktop.exe"&&exe.lexically_normal()==exe&&root.is_absolute()&&root.lexically_normal()==root);
 req(same_path(root.parent_path().wstring(),env(L"RUNNER_TEMP"))&&root.filename()==L"silentexec-native-webview2-758d2457");
 ancestors(exe.parent_path());ancestors(root.parent_path());interactive();auto runtime=machine_runtime();mark("MACHINE_WEBVIEW2_INTERACTIVE_PASS");
 mark("SOURCE_OPEN_BEGIN");auto image=open_file(exe);mark("SOURCE_OPEN_PASS");
 auto orig=file_proof(image.get(),exe,false,true);req(hex(orig.sha)==expected);mark("HELD_SOURCE_IMAGE_DIGEST_PASS");
 new_dir(root);for(auto n:{L"home",L"local",L"roaming",L"temp",L"work",L"wv",L"stage"})new_dir(root/n);
 auto stagedPath=root/L"stage"/L"silent-exec-desktop.exe";
 auto stageProof=copy_staged(image.get(),exe,orig,stagedPath);
 mark("STAGE_REOPEN_BEGIN");auto staged=open_file(stagedPath);
 req(same_proof(stageProof,file_proof(staged.get(),stagedPath))&&same_proof(orig,file_proof(image.get(),exe,false)));
 mark("HELD_APP_IMAGE_PASS");
 auto config=root/L"local"/L"silent-exec";new_dir(config);
 seed(config/L"config.json",R"({"language":"en","mode":"dry_run","backend":"ollama","ollama_url":"http://127.0.0.1:11434","ollama_model":"fixture-chat:1b","safe_mode":true,"fast_router_enabled":true})");
 seed(config/L"local-chat-history.json",R"({"next_id":2,"sessions":[{"id":1,"title":"Fixture unrelated conversation","messages":[{"role":"user","content":"Fixture unrelated question"},{"role":"assistant","content":"Fixture unrelated answer 9201"}]},{"id":2,"title":"Fixture current conversation","messages":[{"role":"user","content":"Fixture selected question"},{"role":"assistant","content":"Fixture selected answer 3817"}]}]})");
 seed(config/L"agent-task-summaries.json",R"({"next_id":0,"records":[]})");
 std::map<fs::path,FileProof> seedproof;for(auto n:{L"config.json",L"local-chat-history.json",L"agent-task-summaries.json"}){auto p=config/n;auto h=open_file(p);seedproof.emplace(p,file_proof(h.get(),p));}
 mark("PRIVATE_SYNTHETIC_HISTORY_PASS");
 req(same_proof(stageProof,file_proof(staged.get(),stagedPath))&&same_proof(orig,file_proof(image.get(),exe,false)));
 const auto receiptPath=root/L"work"/L"native-webview2-host-ready.txt";
 req(GetFileAttributesW(receiptPath.c_str())==INVALID_FILE_ATTRIBUTES&&GetLastError()==ERROR_FILE_NOT_FOUND);
 Owner owner;owner.start(stagedPath,root);
 {Watchdog watchdog(owner);owner.resume();mark("OWNED_JOB_RESUME_PASS");
  auto hwnd=find_window(owner,stagedPath);mark("OWNED_THREAD_WINDOW_PASS");
  auto evidence=inspect_native(owner,hwnd,stagedPath,runtime,receiptPath);
  // Parent owns sole Job handle. Fixed read-only proof is accepted only
  // after exact owned Job termination and retained browser process signal.
  owner.finish();req(WaitForSingleObject(evidence.browser.get(),0)==WAIT_OBJECT_0);
  req(same_proof(evidence.proof,file_proof(evidence.receipt.get(),receiptPath)));
  auto reopened=open_file(receiptPath);req(same_proof(evidence.proof,file_proof(reopened.get(),receiptPath)));
  mark("OWNED_APP_BROWSER_JOB_EXIT_AND_RECEIPT_REPROOF_PASS");
 }
 auto sourceReopen=open_file(exe);auto stageReopen=open_file(stagedPath);
 req(same_proof(orig,file_proof(image.get(),exe,false))&&same_proof(orig,file_proof(sourceReopen.get(),exe,false)));
 req(same_proof(stageProof,file_proof(staged.get(),stagedPath))&&same_proof(stageProof,file_proof(stageReopen.get(),stagedPath)));
 mark("HELD_APP_IMAGE_REPROOF_PASS");
 for(const auto&[p,before]:seedproof){auto h=open_file(p);req(same_proof(before,file_proof(h.get(),p)));}
 mark("SYNTHETIC_HISTORY_CONFIG_AGENT_UNCHANGED_PASS");mark("PASS_NATIVE_WEBVIEW2_READ_ONLY_NO_PROVIDER_PROOF");return 0;
}
int wmain(int argc,wchar_t**argv){try{
 if(argc==2&&std::wstring(argv[1])==L"--preflight"){
  req(env(L"GITHUB_ACTIONS")==L"true"&&env(L"RUNNER_ENVIRONMENT")==L"github-hosted");
  interactive();(void)machine_runtime();mark("PREFLIGHT_INSTALLED_WEBVIEW2_RUNTIME_PASS");return 0;
 }
 return run(argc,argv);
}catch(...){mark("HOLD");return 1;}}
