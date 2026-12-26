// Disposable host CPU diagnostic only. No Android/app wiring.
#include "transcribe.h"
#include <algorithm>
#include <chrono>
#include <cctype>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <iostream>
#include <memory>
#include <string>
#include <vector>

using Clock = std::chrono::steady_clock;
struct Abort { Clock::time_point deadline; unsigned calls = 0; };
static bool abort_at(void *data) {
    auto &a = *static_cast<Abort *>(data);
    ++a.calls;
    return Clock::now() >= a.deadline;
}
static void discard_log(transcribe_log_level, const char *, void *) {}
static uint32_t le32(const unsigned char *p) {
    return uint32_t(p[0]) | (uint32_t(p[1]) << 8) | (uint32_t(p[2]) << 16) | (uint32_t(p[3]) << 24);
}
static bool pcm16(const char *path, std::vector<float> &pcm) {
    std::ifstream file(path, std::ios::binary | std::ios::ate);
    if (!file) return false;
    const auto size = static_cast<std::streamoff>(file.tellg());
    if (size < 44 || size > 480044) return false;
    file.seekg(0);
    std::vector<unsigned char> b(static_cast<size_t>(size));
    if (!file.read(reinterpret_cast<char *>(b.data()), size)) return false;
    if (memcmp(b.data(),"RIFF",4) || memcmp(b.data()+8,"WAVEfmt ",8) ||
        le32(b.data()+4)+8 != b.size() || le32(b.data()+16)!=16 ||
        b[20]!=1 || b[21]!=0 || b[22]!=1 || b[23]!=0 ||
        le32(b.data()+24)!=16000 || le32(b.data()+28)!=32000 ||
        b[32]!=2 || b[33]!=0 || b[34]!=16 || b[35]!=0 ||
        memcmp(b.data()+36,"data",4) || le32(b.data()+40)+44 != b.size() ||
        (b.size()-44)%2) return false;
    pcm.reserve((b.size()-44)/2);
    for (size_t i=44; i<b.size(); i+=2) {
        int sample = int(b[i]) | (int(b[i+1]) << 8);
        if (sample >= 32768) sample -= 65536;
        pcm.push_back(float(sample)/32768.0f);
    }
    return !pcm.empty();
}
int main(int argc, char **argv) {
    // model, canonical mono PCM16 WAV, fixed language, output text file, mode
    if (argc !=6) return 2;
    const std::string lang(argv[3]), mode(argv[5]);
    if ((lang!="ar" && lang!="en") || (mode!="normal" && mode!="abort")) return 3;
    std::vector<float> pcm;
    if (!pcm16(argv[2],pcm)) return 4;
    transcribe_log_set(discard_log,nullptr);
    transcribe_backend_init_params bp;
    transcribe_backend_init_params_init(&bp);
    bp.allowed_backends=TRANSCRIBE_BACKEND_MASK_CPU;
    if(transcribe_init_backends_ex(&bp)!=TRANSCRIBE_OK ||
       transcribe_allowed_backends()!=TRANSCRIBE_BACKEND_MASK_CPU) return 5;
    transcribe_model_load_params mp;
    transcribe_model_load_params_init(&mp);
    mp.backend=TRANSCRIBE_BACKEND_CPU;
    transcribe_model *raw_model=nullptr;
    if(transcribe_model_load_file(argv[1],&mp,&raw_model)!=TRANSCRIBE_OK || !raw_model) return 6;
    std::unique_ptr<transcribe_model,decltype(&transcribe_model_free)> model(raw_model,transcribe_model_free);
    const char *backend_name=transcribe_model_backend(model.get());
    const char *arch=transcribe_model_arch_string(model.get());
    std::string backend=backend_name?backend_name:"";
    std::transform(backend.begin(),backend.end(),backend.begin(),[](unsigned char c){return std::tolower(c);});
    if(backend.find("cpu")==std::string::npos || !arch || std::string(arch)!="cohere_v2") return 7;
    transcribe_session_params sp;
    transcribe_session_params_init(&sp);
    sp.n_threads=4;
    transcribe_session *raw_session=nullptr;
    if(transcribe_session_init(model.get(),&sp,&raw_session)!=TRANSCRIBE_OK || !raw_session) return 8;
    std::unique_ptr<transcribe_session,decltype(&transcribe_session_free)> session(raw_session,transcribe_session_free);
    transcribe_run_params rp;
    transcribe_run_params_init(&rp);
    rp.task=TRANSCRIBE_TASK_TRANSCRIBE;
    rp.timestamps=TRANSCRIBE_TIMESTAMPS_NONE;
    rp.language=lang.c_str();
    rp.transcript_style=TRANSCRIBE_TRANSCRIPT_STYLE_VERBATIM;
    auto start=Clock::now();
    Abort abort{start+std::chrono::milliseconds(100)};
    if(mode=="abort") {
        if(!transcribe_model_supports(model.get(),TRANSCRIBE_FEATURE_CANCELLATION)) return 9;
        transcribe_set_abort_callback(session.get(),abort_at,&abort);
    }
    auto st=transcribe_run(session.get(),pcm.data(),static_cast<int>(pcm.size()),&rp);
    const auto end=Clock::now();
    const auto ms=std::chrono::duration_cast<std::chrono::milliseconds>(end-start).count();
    if(mode=="abort") {
        const bool cancelled=st==TRANSCRIBE_ERR_ABORTED && transcribe_was_aborted(session.get());
        // Partial results are deliberately not read or written.
        std::cout << "{\"abort_calls\":" << abort.calls << ",\"aborted\":" << (cancelled?"true":"false")
                  << ",\"run_ms\":" << ms << ",\"status\":" << static_cast<int>(st) << "}\n";
        return 0;
    }
    if(st!=TRANSCRIBE_OK || transcribe_was_aborted(session.get()) || transcribe_was_truncated(session.get())) return 10;
    const char *text=transcribe_full_text(session.get());
    if(!text || std::strlen(text)>32768) return 11;
    std::ofstream out(argv[4],std::ios::binary);
    if(!out || !(out << text)) return 12;
    std::cout << "{\"run_ms\":" << ms << ",\"cpu\":true}\n";
    return 0;
}
