#include <napi/native_api.h>
#include <multimedia/player_framework/native_avscreen_capture.h>
#include <multimedia/player_framework/native_avcodec_videoencoder.h>
#include <multimedia/player_framework/native_avbuffer.h>
#include <native_window/external_window.h>
#include <arpa/inet.h>
#include <ifaddrs.h>
#include <cstring>
#include <string>
#include <vector>
#include <memory>
#include <random>
#include <mutex>

namespace {
OH_AVScreenCapture *capture = nullptr;
OH_AVCodec *encoder = nullptr;
OHNativeWindow *surface = nullptr;
napi_threadsafe_function channel = nullptr;
std::mutex lock;
struct Event {
    int code;
    std::vector<uint8_t> bytes;
};
void Deliver(napi_env env, napi_value cb, void *, void *data) {
    std::unique_ptr<Event> event(static_cast<Event *>(data));
    if (!env || !cb) return;
    napi_value args[2], self;
    void *dest;
    if (napi_create_arraybuffer(env, event->bytes.size(), &dest, &args[0]) != napi_ok) return;
    if (!event->bytes.empty()) memcpy(dest, event->bytes.data(), event->bytes.size());
    napi_create_int32(env, event->code, &args[1]);
    napi_get_undefined(env, &self);
    napi_call_function(env, self, cb, 2, args, nullptr);
}
void Post(int code, uint8_t *data = nullptr, size_t length = 0, uint32_t flags = 0) {
    auto event = std::make_unique<Event>();
    event->code = code;
    if (length) {
        event->bytes.resize(length + 8);
        uint32_t header[] = {htonl(static_cast<uint32_t>(length)), htonl(flags)};
        memcpy(event->bytes.data(), header, 8);
        memcpy(event->bytes.data()+8, data, length);
    }
    std::lock_guard<std::mutex> guard(lock);
    if (channel && napi_call_threadsafe_function(channel,event.get(),napi_tsfn_nonblocking)==napi_ok) event.release();
}
void Output(OH_AVCodec *codec, uint32_t index, OH_AVBuffer *buf, void *) {
    OH_AVCodecBufferAttr attr{};
    auto data = OH_AVBuffer_GetAddr(buf);
    if (data && OH_AVBuffer_GetBufferAttr(buf, &attr)==AV_ERR_OK && attr.size>0 &&
        attr.size<=2097152 && attr.offset>=0 && attr.offset<=OH_AVBuffer_GetCapacity(buf)-attr.size) {
        Post(0, data+attr.offset, attr.size, attr.flags);
    }
    OH_VideoEncoder_FreeOutputBuffer(codec,index);
}
void Release() {
    {
        std::lock_guard<std::mutex> guard(lock);
        if (channel) napi_release_threadsafe_function(channel,napi_tsfn_abort);
        channel=nullptr;
    }
    if (capture) {
        OH_AVScreenCapture_StopScreenCapture(capture);
        OH_AVScreenCapture_Release(capture);
        capture=nullptr;
    }
    if (encoder) {
        OH_VideoEncoder_Stop(encoder);
        OH_VideoEncoder_Destroy(encoder);
        encoder=nullptr;
    }
    if (surface) { OH_NativeWindow_DestroyNativeWindow(surface); surface=nullptr; }
}
int Prepare() {
    encoder=OH_VideoEncoder_CreateByMime("video/avc");
    if (!encoder) return 1;
    OH_AVCodecCallback cb{};
    cb.onError=[](OH_AVCodec*, int32_t, void*) { Post(-1); };
    cb.onStreamChanged=[](OH_AVCodec*, OH_AVFormat*, void*) {};
    cb.onNeedInputBuffer=[](OH_AVCodec*,uint32_t,OH_AVBuffer*,void*) {};
    cb.onNewOutputBuffer=Output;
    if (OH_VideoEncoder_RegisterCallback(encoder, cb, nullptr)) return 2;
    auto fmt=OH_AVFormat_Create();
    if (!fmt) return 3;
    OH_AVFormat_SetIntValue(fmt,OH_MD_KEY_WIDTH,1280);
    OH_AVFormat_SetIntValue(fmt,OH_MD_KEY_HEIGHT,720);
    OH_AVFormat_SetIntValue(fmt,OH_MD_KEY_PIXEL_FORMAT,AV_PIXEL_FORMAT_SURFACE_FORMAT);
    OH_AVFormat_SetDoubleValue(fmt,OH_MD_KEY_FRAME_RATE,30.0);
    OH_AVFormat_SetLongValue(fmt,OH_MD_KEY_BITRATE,3500000);
    OH_AVFormat_SetIntValue(fmt,OH_MD_KEY_I_FRAME_INTERVAL,1000);
    auto result=OH_VideoEncoder_Configure(encoder,fmt);
    OH_AVFormat_Destroy(fmt);
    if (result) return 4;
    if (OH_VideoEncoder_GetSurface(encoder,&surface)) return 5;
    if (OH_VideoEncoder_Prepare(encoder) || OH_VideoEncoder_Start(encoder)) return 6;
    capture=OH_AVScreenCapture_Create();
    if (!capture) return 7;
    if (OH_AVScreenCapture_SetStateCallback(capture,[](OH_AVScreenCapture*,OH_AVScreenCaptureStateCode s,void*){
        Post(100+static_cast<int>(s));
    },nullptr)) return 8;
    OH_AVScreenCapture_SetErrorCallback(capture,[](OH_AVScreenCapture*,int32_t,void*){Post(-2);},nullptr);
    OH_AVScreenCaptureConfig cfg{};
    cfg.captureMode=OH_CAPTURE_HOME_SCREEN;
    cfg.dataType=OH_ORIGINAL_STREAM;
    auto &video=cfg.videoInfo.videoCapInfo;
    video.videoFrameWidth=1280;
    video.videoFrameHeight=720;
    video.videoSource=OH_VIDEO_SOURCE_SURFACE_RGBA;
    if (OH_AVScreenCapture_Init(capture,cfg)) return 9;
    OH_AVScreenCapture_SetMicrophoneEnabled(capture,false);
    OH_AVScreenCapture_SetCanvasRotation(capture,true);
    if (OH_AVScreenCapture_StartScreenCaptureWithSurface(capture,surface)) return 10;
    return 0;
}
napi_value Start(napi_env env,napi_callback_info info) {
    Release();
    size_t count=1;
    napi_value callback, name, result;
    napi_get_cb_info(env,info,&count,&callback,nullptr,nullptr);
    napi_create_string_utf8(env,"OpenHC cast",NAPI_AUTO_LENGTH,&name);
    int err=11;
    if (count && napi_create_threadsafe_function(env,callback,nullptr,name,12,1,nullptr,nullptr,nullptr,Deliver,&channel)==napi_ok)
        err=Prepare();
    if (err) Release();
    napi_create_int32(env,err,&result);
    return result;
}
napi_value Stop(napi_env env,napi_callback_info) {
    Release();
    napi_value value;
    napi_get_undefined(env,&value);
    return value;
}
napi_value Text(napi_env env,const std::string &s) {
    napi_value value;
    napi_create_string_utf8(env,s.c_str(),s.size(),&value);
    return value;
}
napi_value Addresses(napi_env env,napi_callback_info) {
    ifaddrs *all=nullptr;
    std::string ips;
    if (!getifaddrs(&all)) {
        for (auto p=all;p;p=p->ifa_next) {
            if (!p->ifa_addr || p->ifa_addr->sa_family!=AF_INET) continue;
            auto addr=reinterpret_cast<sockaddr_in*>(p->ifa_addr)->sin_addr;
            auto ip=ntohl(addr.s_addr);
            if ((ip>>24)!=10 && (ip>>16)!=0xc0a8 && (ip>>20)!=0xac1) continue;
            char buf[INET_ADDRSTRLEN];
            if (inet_ntop(AF_INET,&addr,buf,sizeof(buf))) ips+=std::string(p->ifa_name)+"   "+buf+"\n";
        }
        freeifaddrs(all);
    }
    return Text(env,ips);
}
napi_value Code(napi_env env,napi_callback_info) {
    std::random_device rng;
    return Text(env,std::to_string(std::uniform_int_distribution<int>(100000,999999)(rng)));
}
napi_value Init(napi_env env,napi_value exports) {
    napi_property_descriptor methods[]={
      {"start",nullptr,Start,nullptr,nullptr,nullptr,napi_default,nullptr},
      {"stop",nullptr,Stop,nullptr,nullptr,nullptr,napi_default,nullptr},
      {"addresses",nullptr,Addresses,nullptr,nullptr,nullptr,napi_default,nullptr},
      {"code",nullptr,Code,nullptr,nullptr,nullptr,napi_default,nullptr}};
    napi_define_properties(env,exports,4,methods);
    return exports;
}
napi_module module={1,0,nullptr,Init,"cast",nullptr,{0}};
}
extern "C" __attribute__((constructor)) void RegisterCast() { napi_module_register(&module); }
