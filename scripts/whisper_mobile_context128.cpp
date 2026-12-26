#include "whisper.h"
#include <algorithm>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <iostream>
#include <memory>
#include <string>
#include <vector>

// Test-only host driver. Exact mobile reduced-context parameters from
// android-agent/whisper-native/src/main/cpp/whisper_native.cpp, except JNI and
// cancellation (these were tested separately). No microphone, network or dispatch.
int main(int argc, char **argv) {
    if (argc != 6) return 1;
    const std::string mode(argv[1]), lang(argv[4]);
    if ((mode != "vad" && mode != "decode") || (lang != "en" && lang != "ar")) return 2;
    std::ifstream f(argv[5], std::ios::binary | std::ios::ate);
    if (!f) return 3;
    const auto size = static_cast<std::streamoff>(f.tellg());
    if (size < 44 + 3200 || size > 44 + 81920) return 3;
    std::vector<unsigned char> bytes(static_cast<size_t>(size));
    f.seekg(0);
    if (!f.read(reinterpret_cast<char*>(bytes.data()), bytes.size())) return 3;
    auto u16 = [&](int n){ return uint16_t(bytes[n]) | (uint16_t(bytes[n+1]) << 8); };
    auto u32 = [&](int n){ return uint32_t(bytes[n]) | (uint32_t(bytes[n+1]) << 8) | (uint32_t(bytes[n+2]) << 16) | (uint32_t(bytes[n+3]) << 24); };
    if (memcmp(bytes.data(),"RIFF",4) || memcmp(bytes.data()+8,"WAVEfmt ",8) ||
        u32(4) != bytes.size()-8 || u32(16)!=16 || u16(20)!=1 || u16(22)!=1 ||
        u32(24)!=16000 || u32(28)!=32000 || u16(32)!=2 || u16(34)!=16 ||
        memcmp(bytes.data()+36,"data",4) || u32(40)!=bytes.size()-44 || (bytes.size()-44)%2) return 3;
    std::vector<float> pcm((bytes.size()-44)/2);
    for(size_t i=0;i<pcm.size();++i) {
        int n=u16(44+2*i); if(n>=32768)n-=65536;
        pcm[i]=float(n)/32768.0f;
    }
    std::fill(bytes.begin(),bytes.end(),0);
    whisper_log_set([](enum ggml_log_level, const char *, void *){},nullptr);
    int count = 0;
    {
        auto vp=whisper_vad_default_context_params();
        vp.use_gpu=false; vp.n_threads=1;
        std::unique_ptr<whisper_vad_context,decltype(&whisper_vad_free)> vctx(
            whisper_vad_init_from_file_with_params(argv[3],vp),&whisper_vad_free);
        if(!vctx)return 4;
        std::unique_ptr<whisper_vad_segments,decltype(&whisper_vad_free_segments)> seg(
            whisper_vad_segments_from_samples(vctx.get(),whisper_vad_default_params(),pcm.data(),pcm.size()),
            &whisper_vad_free_segments);
        if(!seg)return 4;
        count=whisper_vad_segments_n_segments(seg.get());
        if(count<0)return 4;
    }
    if(mode=="vad" || count==0){std::cout<<(count>0?1:0)<<"\n";return 0;}
    auto cp=whisper_context_default_params();cp.use_gpu=false;
    std::unique_ptr<whisper_context,decltype(&whisper_free)> ctx(
        whisper_init_from_file_with_params(argv[2],cp),&whisper_free);
    if(!ctx||whisper_n_audio_ctx(ctx.get())<128)return 5;
    auto p=whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    p.n_threads=2;p.audio_ctx=128;p.language=lang.c_str();p.detect_language=false;
    p.translate=false;p.no_context=true;p.no_timestamps=true;p.single_segment=true;
    p.print_special=false;p.print_progress=false;p.print_realtime=false;p.print_timestamps=false;
    p.max_tokens=16;p.temperature_inc=0.0f;
    if(whisper_full(ctx.get(),p,pcm.data(),pcm.size()) != 0)return 6;
    int nseg=whisper_full_n_segments(ctx.get());if(nseg<0||nseg>16)return 7;
    std::string transcript;
    for(int i=0;i<nseg;++i){auto t=whisper_full_get_segment_text(ctx.get(),i);if(!t)return 7;
        size_t left=16384-transcript.size(), n=strnlen(t,left+1);if(n>left)return 7;
        transcript.append(t,n);}
    std::fill(pcm.begin(),pcm.end(),0);
    std::cout<<"1\n"<<transcript;
    return 0;
}
