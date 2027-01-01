// SPDX-License-Identifier: Apache-2.0
// Disposable host-only Kirinki-Global qualification driver. No network or actions.
#include "kirinki.h"
#include <cerrno>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <limits>
#include <signal.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>
#include <vector>

namespace {
constexpr size_t kMaxSamples = 15u * 16000u;
constexpr size_t kMaxText = 32768u;
bool read_all(int fd, void* raw, size_t left) {
    auto* p=static_cast<unsigned char*>(raw);
    while (left) {
        const ssize_t n=read(fd,p,left);
        if (n<0 && errno==EINTR) continue;
        if (n<=0) return false;
        p+=n; left-=static_cast<size_t>(n);
    }
    return true;
}
bool write_all(int fd,const char* p,size_t left) {
    while (left) {
        const ssize_t n=write(fd,p,left);
        if (n<0 && errno==EINTR) continue;
        if (n<=0) return false;
        p+=n; left-=static_cast<size_t>(n);
    }
    return true;
}
bool owned_parent(const char* s) {
    char* end=nullptr; errno=0;
    const long p=strtol(s,&end,10);
    int sig=0;
    return errno==0 && end!=s && *end=='\0' && p>1 &&
           p<=std::numeric_limits<pid_t>::max() && getppid()==p &&
           getsid(0)==getpid() && getpgid(0)==getpid() &&
           prctl(PR_GET_PDEATHSIG,&sig,0,0,0)==0 && sig==SIGKILL;
}
bool input(const char* path,std::vector<float>& pcm) {
    const int fd=open(path,O_RDONLY|O_CLOEXEC|O_NOFOLLOW);
    if (fd<0) return false;
    struct stat st{};
    bool ok=fstat(fd,&st)==0 && S_ISREG(st.st_mode) && st.st_size>0 &&
            st.st_size%static_cast<off_t>(sizeof(float))==0 &&
            st.st_size<=static_cast<off_t>(kMaxSamples*sizeof(float));
    if (ok) {
        pcm.resize(static_cast<size_t>(st.st_size)/sizeof(float));
        ok=read_all(fd,pcm.data(),pcm.size()*sizeof(float));
        unsigned char extra=0;
        if (ok) ok=read(fd,&extra,1)==0;
    }
    if (close(fd)!=0) ok=false;
    if (!ok) return false;
    for (float v:pcm) if (!std::isfinite(v)||v<-1.0f||v>1.0f) return false;
    return true;
}
struct Model {
    kirinki_global_t* handle=nullptr;
    ~Model() { if (handle) kirinki_global_destroy(handle); }
};
struct Result {
    kirinki_result_t result{};
    ~Result() { kirinki_result_free(&result); }
};
}

int main(int argc,char** argv) {
    // driver model.kbin lang input.f32 output.private.txt supervisor_pid
    static_assert(sizeof(float)==4 && std::numeric_limits<float>::is_iec559);
    if (argc!=6 || !owned_parent(argv[5]) || strcmp(kirinki_version(),"1.0.0")!=0) return 10;
    if (KIRINKI_ABI_VERSION_MAJOR!=1 || KIRINKI_ABI_VERSION_MINOR!=0 || KIRINKI_ABI_VERSION_PATCH!=0 ||
        KIRINKI_SAMPLE_RATE!=16000) return 11;
    const bool arabic=strcmp(argv[2],"ar")==0;
    if (!arabic && strcmp(argv[2],"en")!=0) return 12;
    const auto lang=arabic ? KIRINKI_LANG_AR : KIRINKI_LANG_EN;
    std::vector<float> pcm;
    if (!input(argv[3],pcm)) return 13;
    auto cfg=kirinki_config_default();
    cfg.profile=KIRINKI_PROFILE_MAIN_APP_15S;
    cfg.num_threads=4;
    cfg.use_mmap=1;
    cfg.verify_checksum=1;
    cfg.big_core_affinity=0;
    cfg.load_edit_model=0;
    cfg.apply_itn=0;
    Model model;
    if (kirinki_global_open(argv[1],&cfg,&model.handle)!=KIRINKI_OK || !model.handle) return 14;
    auto opt=kirinki_global_options_default();
    opt.language=lang;
    opt.mode=KIRINKI_MODE_VERBATIM;
    opt.lid_callback=nullptr;
    opt.lid_user_data=nullptr;
    opt.return_token_ids=0;
    Result holder;
    auto& r=holder.result;
    if (kirinki_global_transcribe_f32(model.handle,pcm.data(),pcm.size(),&opt,&r)!=KIRINKI_OK) return 15;
    if (!r.raw_text || !r.text || r.language!=lang || r.mode!=KIRINKI_MODE_VERBATIM ||
        r.num_chunks!=1 || r.token_ids || r.num_token_ids!=0) return 16;
    const size_t n=strnlen(r.raw_text,kMaxText+1);
    const size_t finaln=strnlen(r.text,kMaxText+1);
    if (n>kMaxText || finaln!=n || memcmp(r.raw_text,r.text,n)!=0) return 17;
    // Exactly the returned verbatim text, including blank output. No filtering.
    const int fd=open(argv[4],O_WRONLY|O_CREAT|O_EXCL|O_NOFOLLOW|O_CLOEXEC,0600);
    if (fd<0) return 18;
    bool ok=write_all(fd,r.raw_text,n);
    if (close(fd)!=0) ok=false;
    if (!ok) return 19;
    if (!owned_parent(argv[5])) return 20;
    // Library cleanup precedes capability receipt and process exit.
    kirinki_result_free(&r);
    r={};
    kirinki_global_destroy(model.handle);
    model.handle=nullptr;
    return printf("KIRINKI_DRIVER_OK abi=1.0.0 threads=4 mode=verbatim owned_session=1 pdeathsig=9 windows=1 lang=%s\n",argv[2])>0 &&
           fflush(stdout)==0 ? 0 : 21;
}
