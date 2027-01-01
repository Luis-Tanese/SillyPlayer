#include <jni.h>
#include <unistd.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <cerrno>
#include <cstdio>
#include <limits>
#include <chrono>
#include <string>
#include <vector>
#include <memory>
#include <algorithm>
#include <cmath>
#include <json.hpp>
#include <taglib/fileref.h>
#include <taglib/tiostream.h>
#include <taglib/tpropertymap.h>
#include <taglib/mpegfile.h>
#include <taglib/id3v2tag.h>
#include <taglib/attachedpictureframe.h>
#include <taglib/synchronizedlyricsframe.h>
#include <taglib/unsynchronizedlyricsframe.h>
#include <taglib/flacfile.h>
#include <taglib/flacpicture.h>
#include <taglib/mp4file.h>
#include <taglib/mp4tag.h>
#include <taglib/mp4coverart.h>
#include <taglib/opusfile.h>
#include <taglib/vorbisfile.h>
#include <taglib/xiphcomment.h>
extern "C" {
#include <libavformat/avformat.h>
#include <libavcodec/avcodec.h>
#include <libswresample/swresample.h>
#include <libavutil/opt.h>
#include <libavutil/audio_fifo.h>
}
using json=nlohmann::json;
static std::string str(JNIEnv*e,jstring s){
 if(!s)return {};
 jclass c=e->FindClass("java/lang/String");
 if(!c){e->ExceptionClear();return {};}
 jmethodID m=e->GetMethodID(c,"getBytes","(Ljava/lang/String;)[B");
 jstring encoding=e->NewStringUTF("UTF-8");
 if(!m||!encoding){if(encoding)e->DeleteLocalRef(encoding);e->DeleteLocalRef(c);e->ExceptionClear();return {};}
 auto a=static_cast<jbyteArray>(e->CallObjectMethod(s,m,encoding));
 std::string out;
 if(!e->ExceptionCheck()&&a){
  jsize len=e->GetArrayLength(a);
  if(len>0){
   out.resize(static_cast<size_t>(len));
   e->GetByteArrayRegion(a,0,len,reinterpret_cast<jbyte*>(out.data()));
   if(e->ExceptionCheck()){e->ExceptionClear();out.clear();}
  }
 }else if(e->ExceptionCheck()){e->ExceptionClear();}
 if(a)e->DeleteLocalRef(a);
 e->DeleteLocalRef(encoding);
 e->DeleteLocalRef(c);
 return out;
}
static jstring jstr(JNIEnv*e,const std::string&s){
 jbyteArray a=e->NewByteArray(static_cast<jsize>(s.size()));
 if(!a)return nullptr;
 if(!s.empty()){
  e->SetByteArrayRegion(a,0,static_cast<jsize>(s.size()),reinterpret_cast<const jbyte*>(s.data()));
  if(e->ExceptionCheck()){e->DeleteLocalRef(a);return nullptr;}
 }
 jclass c=e->FindClass("java/lang/String");
 if(!c){e->DeleteLocalRef(a);return nullptr;}
 jmethodID m=e->GetMethodID(c,"<init>","([BLjava/lang/String;)V");
 jstring charset=e->NewStringUTF("UTF-8");
 jstring result=nullptr;
 if(m&&charset){
  result=static_cast<jstring>(e->NewObject(c,m,a,charset));
  if(e->ExceptionCheck()){if(result)e->DeleteLocalRef(result);result=nullptr;}
 }
 if(charset)e->DeleteLocalRef(charset);
 e->DeleteLocalRef(c);
 e->DeleteLocalRef(a);
 return result;
}
static void fail(JNIEnv*e,const std::string&message){
 if(e->ExceptionCheck())return;
 jclass c=e->FindClass("java/io/IOException");
 if(!c)return;
 e->ThrowNew(c,message.c_str());
 e->DeleteLocalRef(c);
}
class Descriptor:public TagLib::IOStream {
 int fd;std::string label;
public:
 Descriptor(int source,std::string name):fd(dup(source)),label(std::move(name)){if(fd>=0)lseek(fd,0,SEEK_SET);}
 ~Descriptor()override{if(fd>=0)close(fd);}
 TagLib::FileName name()const override{return label.c_str();}
 // retry EINTR and short reads so FUSE/SAF descriptors never truncate blocks
 TagLib::ByteVector readBlock(unsigned long n)override{
  if(fd<0||n==0||n>16*1024*1024)return {};
  TagLib::ByteVector data(static_cast<unsigned int>(n));
  unsigned long total=0;
  while(total<n){
   ssize_t got=read(fd,data.data()+total,n-total);
   if(got>0)total+=static_cast<unsigned long>(got);
   else if(got==0)break;
   else if(errno==EINTR)continue;
   else return {};
  }
  data.resize(static_cast<unsigned int>(total));
  return data;
 }
 void writeBlock(const TagLib::ByteVector&)override{}
 void insert(const TagLib::ByteVector&,unsigned long,unsigned long)override{}
 void removeBlock(unsigned long,unsigned long)override{}
 bool readOnly()const override{return true;}
 bool isOpen()const override{return fd>=0;}
 void seek(long offset,Position origin=Beginning)override{if(fd>=0)lseek(fd,offset,origin==Beginning?SEEK_SET:origin==Current?SEEK_CUR:SEEK_END);}
 void clear()override{}
 long tell()const override{return lseek(fd,0,SEEK_CUR);}
 long length()override{struct stat s{};return fstat(fd,&s)==0?s.st_size:0;}
 void truncate(long)override{}
};
static std::string field(const TagLib::PropertyMap&p,const char*name){auto values=p[name];return values.isEmpty()?std::string():values.front().to8Bit(true);}
static TagLib::Ogg::XiphComment *xiphTag(TagLib::File *file) {
 if(auto opus=dynamic_cast<TagLib::Ogg::Opus::File*>(file))return opus->tag();
 if(auto vorbis=dynamic_cast<TagLib::Ogg::Vorbis::File*>(file))return vorbis->tag();
 return nullptr;
}
static TagLib::ByteVector cover(TagLib::File*f){
 if(auto tag=xiphTag(f)){auto pictures=tag->pictureList();if(!pictures.isEmpty())return pictures.front()->data();}
 if(auto m=dynamic_cast<TagLib::MPEG::File*>(f)){auto tag=m->ID3v2Tag();if(tag){auto frames=tag->frameList("APIC");if(!frames.isEmpty())if(auto picture=dynamic_cast<TagLib::ID3v2::AttachedPictureFrame*>(frames.front()))return picture->picture();}}
 if(auto flac=dynamic_cast<TagLib::FLAC::File*>(f)){auto list=flac->pictureList();if(!list.isEmpty())return list.front()->data();}
 if(auto mp4=dynamic_cast<TagLib::MP4::File*>(f)){if(auto tag=mp4->tag()){auto items=tag->itemMap();if(items.contains("covr")){auto list=items["covr"].toCoverArtList();if(!list.isEmpty())return list.front().data();}}}
 return {};
}
static std::string readEmbeddedLyrics(const TagLib::FileRef& ref){
 if(auto m=dynamic_cast<TagLib::MPEG::File*>(ref.file())){
  if(auto tag=m->ID3v2Tag()){
   auto syltFrames=tag->frameList("SYLT");
   if(!syltFrames.isEmpty()){
    if(auto sylt=dynamic_cast<TagLib::ID3v2::SynchronizedLyricsFrame*>(syltFrames.front())){
     if(sylt->timestampFormat()==TagLib::ID3v2::SynchronizedLyricsFrame::AbsoluteMilliseconds){
      std::string out;
      for(const auto& item:sylt->synchedText()){
       int ms=std::max(0,static_cast<int>(item.time));
       char buf[32];
       snprintf(buf,sizeof(buf),"[%02d:%02d.%02d]",ms/60000,(ms%60000)/1000,(ms%1000)/10);
       out+=buf;out+=item.text.to8Bit(true);out+="\n";
      }
      if(!out.empty())return out;
     }
    }
   }
   auto usltFrames=tag->frameList("USLT");
   if(!usltFrames.isEmpty())if(auto uslt=dynamic_cast<TagLib::ID3v2::UnsynchronizedLyricsFrame*>(usltFrames.front())){auto s=uslt->text().to8Bit(true);if(!s.empty())return s;}
  }
 }
 auto p=ref.file()->properties();
 auto lyr=field(p,"LYRICS");
 if(lyr.empty())lyr=field(p,"UNSYNCEDLYRICS");
 return lyr;
}
static double parseRgDb(const TagLib::PropertyMap& p, const char* rgKey, const char* r128Key){
 auto raw=field(p,rgKey);
 if(!raw.empty()){try{return std::stod(raw);}catch(...){}}
 auto r128=field(p,r128Key);
 if(!r128.empty()){try{return std::stod(r128)/256.0;}catch(...){}}
 return 0.0;
}
static json buildTagsJson(const TagLib::FileRef& ref){
 auto p=ref.file()->properties();auto tag=ref.tag();auto comment=tag?tag->comment().to8Bit(true):std::string();if(comment.empty())comment=field(p,"COMMENT");auto purl=field(p,"PURL");if(purl.empty())purl=field(p,"URL");if(purl.empty())purl=field(p,"WOAS");
 return {{"title",tag?tag->title().to8Bit(true):""},{"artist",tag?tag->artist().to8Bit(true):""},{"album",tag?tag->album().to8Bit(true):""},{"albumArtist",field(p,"ALBUMARTIST")},{"genre",tag?tag->genre().to8Bit(true):""},{"comment",comment},{"purl",purl},{"lyrics",readEmbeddedLyrics(ref)},{"rgTrackDb",parseRgDb(p,"REPLAYGAIN_TRACK_GAIN","R128_TRACK_GAIN")},{"rgAlbumDb",parseRgDb(p,"REPLAYGAIN_ALBUM_GAIN","R128_ALBUM_GAIN")},{"year",tag?tag->year():0},{"number",tag?tag->track():0},{"duration",ref.audioProperties()?ref.audioProperties()->lengthInMilliseconds()/1000.0:0.0}};
}
// replace invalid UTF-8 bytes so one bad tag byte never drops all metadata for the song
static std::string dumpTagsJson(const TagLib::FileRef& ref){return buildTagsJson(ref).dump(-1,' ',false,json::error_handler_t::replace);}
extern "C" JNIEXPORT jstring JNICALL Java_dev_sillyplayer_media_NativeMedia_tags(JNIEnv*e,jobject,jint fd,jstring name){
 try{Descriptor stream(fd,str(e,name));TagLib::FileRef ref(&stream,true,TagLib::AudioProperties::Fast);if(ref.isNull())return jstr(e,"{}");return jstr(e,dumpTagsJson(ref));}catch(const std::exception&x){fail(e,x.what());return nullptr;}}
// read both tags and embedded cover in one TagLib::FileRef open during library indexing
extern "C" JNIEXPORT jstring JNICALL Java_dev_sillyplayer_media_NativeMedia_inspect(JNIEnv*e,jobject,jint fd,jstring name,jobjectArray outArt){
 try{Descriptor stream(fd,str(e,name));TagLib::FileRef ref(&stream,true,TagLib::AudioProperties::Fast);if(ref.isNull())return jstr(e,"{}");if(outArt && e->GetArrayLength(outArt)>0){auto data=cover(ref.file());if(!data.isEmpty() && data.size()<=8*1024*1024){auto bytes=e->NewByteArray(data.size());if(!bytes)return nullptr;e->SetByteArrayRegion(bytes,0,data.size(),reinterpret_cast<const jbyte*>(data.data()));if(e->ExceptionCheck()){e->DeleteLocalRef(bytes);return nullptr;}e->SetObjectArrayElement(outArt,0,bytes);e->DeleteLocalRef(bytes);if(e->ExceptionCheck())return nullptr;}}return jstr(e,dumpTagsJson(ref));}catch(const std::exception&x){fail(e,x.what());return nullptr;}}
extern "C" JNIEXPORT jbyteArray JNICALL Java_dev_sillyplayer_media_NativeMedia_artwork(JNIEnv*e,jobject,jint fd,jstring name){try{Descriptor stream(fd,str(e,name));TagLib::FileRef ref(&stream,false);if(ref.isNull())return nullptr;auto data=cover(ref.file());if(data.isEmpty()||data.size()>8*1024*1024)return nullptr;auto result=e->NewByteArray(data.size());if(!result)return nullptr;e->SetByteArrayRegion(result,0,data.size(),reinterpret_cast<const jbyte*>(data.data()));if(e->ExceptionCheck()){e->DeleteLocalRef(result);return nullptr;}return result;}catch(...){return nullptr;}}
extern "C" JNIEXPORT jboolean JNICALL Java_dev_sillyplayer_media_NativeMedia_edit(JNIEnv*e,jobject,jstring path,jstring tags,jstring artwork){try{auto p=str(e,path);TagLib::FileRef ref(p.c_str());if(ref.isNull()||ref.file()->readOnly())return false;auto values=json::parse(str(e,tags));auto properties=ref.file()->properties();for(auto name:{"title","artist","album","albumArtist","genre","comment","lyrics"})if(values.contains(name)){auto key=std::string(name);if(key=="albumArtist")key="ALBUMARTIST";else std::transform(key.begin(),key.end(),key.begin(),::toupper);auto value=values[name].get<std::string>();if(value.empty())properties.erase(key.c_str());else properties.replace(key.c_str(),TagLib::StringList(TagLib::String(value,TagLib::String::UTF8)));}if(values.contains("year")&&values["year"].is_number_integer()){int y=values["year"].get<int>();if(y>0)properties.replace("DATE",TagLib::StringList(TagLib::String(std::to_string(y),TagLib::String::UTF8)));}if(values.contains("trackNumber")&&values["trackNumber"].is_number_integer()){int n=values["trackNumber"].get<int>();if(n>0)properties.replace("TRACKNUMBER",TagLib::StringList(TagLib::String(std::to_string(n),TagLib::String::UTF8)));}ref.file()->setProperties(properties);auto imagePath=str(e,artwork);if(!imagePath.empty()){std::unique_ptr<FILE,decltype(&fclose)> f(fopen(imagePath.c_str(),"rb"),&fclose);if(!f)return false;std::vector<char> bytes;char block[65536];size_t n;while((n=fread(block,1,sizeof block,f.get()))>0 && bytes.size()<=8*1024*1024)bytes.insert(bytes.end(),block,block+n);f.reset();if(bytes.empty()||bytes.size()>8*1024*1024)return false;TagLib::ByteVector data(bytes.data(),bytes.size());bool png=bytes.size()>4&&static_cast<unsigned char>(bytes[0])==137;
 if(auto m=dynamic_cast<TagLib::MPEG::File*>(ref.file())){auto tag=m->ID3v2Tag(true);if(!tag)return false;tag->removeFrames("APIC");auto picture=new TagLib::ID3v2::AttachedPictureFrame;picture->setType(TagLib::ID3v2::AttachedPictureFrame::FrontCover);picture->setMimeType(png?"image/png":"image/jpeg");picture->setPicture(data);tag->addFrame(picture);}
 else if(auto flac=dynamic_cast<TagLib::FLAC::File*>(ref.file())){flac->removePictures();auto picture=new TagLib::FLAC::Picture;picture->setType(TagLib::FLAC::Picture::FrontCover);picture->setMimeType(png?"image/png":"image/jpeg");picture->setData(data);flac->addPicture(picture);}
 else if(auto mp4=dynamic_cast<TagLib::MP4::File*>(ref.file())){auto tag=mp4->tag();if(!tag)return false;TagLib::MP4::CoverArtList covers;covers.append(TagLib::MP4::CoverArt(png?TagLib::MP4::CoverArt::PNG:TagLib::MP4::CoverArt::JPEG,data));tag->setItem("covr",TagLib::MP4::Item(covers));}else if(auto tag=xiphTag(ref.file())){tag->removeAllPictures();auto picture=new TagLib::FLAC::Picture;picture->setType(TagLib::FLAC::Picture::FrontCover);picture->setMimeType(png?"image/png":"image/jpeg");picture->setData(data);tag->addPicture(picture);}else return false;
 }return ref.file()->save();}catch(const std::exception&x){fail(e,x.what());return false;}}
struct Samples {
 uint8_t**data=nullptr;
 int capacity=0;
 void ensure(int channels,int nbSamples,AVSampleFormat fmt){
  if(data && capacity>=nbSamples)return;
  reset();
  if(av_samples_alloc_array_and_samples(&data,nullptr,channels,nbSamples,fmt,0)<0)throw std::bad_alloc();
  capacity=nbSamples;
 }
 void reset(){if(data){av_freep(&data[0]);av_freep(&data);data=nullptr;capacity=0;}}
 ~Samples(){reset();}
};
struct Progress {
 JNIEnv*e;
 jobject callback;
 jmethodID method;
 bool cancelled=false;
 std::chrono::steady_clock::time_point lastCall{};
 bool hasCalled=false;
 // throttle JNI progress crossings to ~200ms instead of once per demuxed packet
 bool update(int64_t n,int64_t total,bool force=false){
  if(!callback||!method||cancelled)return false;
  auto now=std::chrono::steady_clock::now();
  if(!force && hasCalled && std::chrono::duration_cast<std::chrono::milliseconds>(now-lastCall).count()<200)return true;
  if(e->ExceptionCheck()){cancelled=true;return false;}
  lastCall=now;
  hasCalled=true;
  jboolean keepGoing=e->CallBooleanMethod(callback,method,jlong(n),jlong(total));
  if(e->ExceptionCheck()){cancelled=true;return false;}
  cancelled=!keepGoing;
  return !cancelled;
 }
};
static int pickMp3SampleRate(const AVCodec*enc,int srcRate){
 int clamped=std::min(srcRate,48000);
 if(!enc->supported_samplerates)return clamped>0?clamped:44100;
 int best=0;
 int bestDiff=std::numeric_limits<int>::max();
 for(const int*r=enc->supported_samplerates;*r!=0;++r){
  if(*r<=0||*r>48000)continue;
  int diff=*r>clamped?*r-clamped:clamped-*r;
  if(diff<bestDiff||(diff==bestDiff&&*r>best)){bestDiff=diff;best=*r;}
 }
 return best>0?best:44100;
}
static int interrupt(void*opaque){auto p=static_cast<Progress*>(opaque);return !p->update(0,-1);}
static std::string avError(int value){char buffer[AV_ERROR_MAX_STRING_SIZE];av_strerror(value,buffer,sizeof buffer);return buffer;}
extern "C" JNIEXPORT jboolean JNICALL Java_dev_sillyplayer_media_NativeMedia_convert(JNIEnv*e,jobject,jstring input,jstring output,jboolean mp3,jstring certificates,jstring headers,jobject callback){
 if(!callback){fail(e,"Progress callback is null");return false;}
 jclass callbackClass=e->GetObjectClass(callback);
 if(!callbackClass)return false;
 jmethodID updateMethod=e->GetMethodID(callbackClass,"update","(JJ)Z");
 e->DeleteLocalRef(callbackClass);
 if(!updateMethod)return false;
 auto in=str(e,input),out=str(e,output),ca=str(e,certificates),h=str(e,headers);
 Progress progress{e,callback,updateMethod};
 AVFormatContext*src=avformat_alloc_context(),*dst=nullptr;AVCodecContext*decoder=nullptr,*encoder=nullptr;SwrContext*swr=nullptr;AVAudioFifo*fifo=nullptr;AVFrame*decoded=av_frame_alloc(),*encoded=av_frame_alloc();AVPacket*packet=av_packet_alloc(),*outPacket=av_packet_alloc();AVDictionary*options=nullptr;bool success=false;int64_t pts=0;Samples resampleBuf;
 auto require=[&](int rc){if(rc<0)throw std::runtime_error(avError(rc));};
 auto release=[&]{resampleBuf.reset();av_dict_free(&options);if(fifo)av_audio_fifo_free(fifo);swr_free(&swr);avcodec_free_context(&decoder);avcodec_free_context(&encoder);av_frame_free(&decoded);av_frame_free(&encoded);av_packet_free(&packet);av_packet_free(&outPacket);avformat_close_input(&src);if(dst){if(dst->pb)avio_closep(&dst->pb);avformat_free_context(dst);}};
 try{
  if(!src||!decoded||!encoded||!packet||!outPacket)throw std::bad_alloc();
  src->interrupt_callback={interrupt,&progress};av_dict_set(&options,"tls_verify","1",0);if(!ca.empty())av_dict_set(&options,"ca_file",ca.c_str(),0);if(!h.empty())av_dict_set(&options,"headers",h.c_str(),0);av_dict_set(&options,"rw_timeout","20000000",0);
  require(avformat_open_input(&src,in.c_str(),nullptr,&options));require(avformat_find_stream_info(src,nullptr));int index=av_find_best_stream(src,AVMEDIA_TYPE_AUDIO,-1,-1,nullptr,0);require(index);auto stream=src->streams[index];
  require(avformat_alloc_output_context2(&dst,nullptr,mp3?"mp3":nullptr,out.c_str()));auto target=avformat_new_stream(dst,nullptr);if(!target)throw std::bad_alloc();av_dict_copy(&dst->metadata,src->metadata,0);
  if(mp3){auto dec=avcodec_find_decoder(stream->codecpar->codec_id);if(!dec)throw std::runtime_error("Unsupported audio decoder");decoder=avcodec_alloc_context3(dec);if(!decoder)throw std::bad_alloc();require(avcodec_parameters_to_context(decoder,stream->codecpar));require(avcodec_open2(decoder,dec,nullptr));if(decoder->sample_rate<=0||decoder->ch_layout.nb_channels<=0)throw std::runtime_error("Invalid audio stream parameters");auto enc=avcodec_find_encoder_by_name("libmp3lame");if(!enc)throw std::runtime_error("MP3 encoder is unavailable");if(!enc->sample_fmts)throw std::runtime_error("MP3 encoder sample format is unavailable");encoder=avcodec_alloc_context3(enc);if(!encoder)throw std::bad_alloc();encoder->sample_rate=pickMp3SampleRate(enc,decoder->sample_rate);encoder->sample_fmt=enc->sample_fmts[0];encoder->time_base={1,encoder->sample_rate};
// av_channel_layout_default returns void in this ffmpeg build so verify with av_channel_layout_check
av_channel_layout_default(&encoder->ch_layout,std::min(2,decoder->ch_layout.nb_channels));if(!av_channel_layout_check(&encoder->ch_layout))throw std::runtime_error("Invalid output channel layout");encoder->flags|=AV_CODEC_FLAG_QSCALE;encoder->global_quality=2*FF_QP2LAMBDA;if(dst->oformat->flags&AVFMT_GLOBALHEADER)encoder->flags|=AV_CODEC_FLAG_GLOBAL_HEADER;require(avcodec_open2(encoder,enc,nullptr));require(avcodec_parameters_from_context(target->codecpar,encoder));target->time_base=encoder->time_base;require(swr_alloc_set_opts2(&swr,&encoder->ch_layout,encoder->sample_fmt,encoder->sample_rate,&decoder->ch_layout,decoder->sample_fmt,decoder->sample_rate,0,nullptr));require(swr_init(swr));fifo=av_audio_fifo_alloc(encoder->sample_fmt,encoder->ch_layout.nb_channels,encoder->frame_size*4);if(!fifo)throw std::bad_alloc();
  }else {require(avcodec_parameters_copy(target->codecpar,stream->codecpar));target->codecpar->codec_tag=0;target->time_base=stream->time_base;}
  require(avio_open(&dst->pb,out.c_str(),AVIO_FLAG_WRITE));require(avformat_write_header(dst,nullptr));
  const int64_t totalBytes=src->pb?avio_size(src->pb):-1;
  auto drain=[&]{while(true){int rc=avcodec_receive_packet(encoder,outPacket);if(rc==AVERROR(EAGAIN)||rc==AVERROR_EOF)break;require(rc);av_packet_rescale_ts(outPacket,encoder->time_base,target->time_base);outPacket->stream_index=target->index;require(av_interleaved_write_frame(dst,outPacket));av_packet_unref(outPacket);}};
  auto consume=[&](bool final){while(av_audio_fifo_size(fifo)>=encoder->frame_size || (final&&av_audio_fifo_size(fifo)>0)){const int count=std::min(av_audio_fifo_size(fifo),encoder->frame_size);if(!encoded->buf[0] || encoded->nb_samples!=count || av_frame_make_writable(encoded)<0){av_frame_unref(encoded);encoded->format=encoder->sample_fmt;encoded->sample_rate=encoder->sample_rate;require(av_channel_layout_copy(&encoded->ch_layout,&encoder->ch_layout));encoded->nb_samples=count;require(av_frame_get_buffer(encoded,0));}const int readCount=av_audio_fifo_read(fifo,reinterpret_cast<void**>(encoded->data),count);if(readCount<count)throw std::runtime_error("Failed to read audio FIFO");encoded->pts=pts;pts+=count;require(avcodec_send_frame(encoder,encoded));drain();}};
  auto writeToFifo=[&](int got){if(av_audio_fifo_space(fifo)<got)require(av_audio_fifo_realloc(fifo,av_audio_fifo_size(fifo)+got));const int written=av_audio_fifo_write(fifo,reinterpret_cast<void**>(resampleBuf.data),got);if(written<got)throw std::runtime_error("Failed to write audio FIFO");};
  auto receive=[&]{while(true){int rc=avcodec_receive_frame(decoder,decoded);if(rc==AVERROR(EAGAIN)||rc==AVERROR_EOF)break;require(rc);int n=av_rescale_rnd(swr_get_delay(swr,decoder->sample_rate)+decoded->nb_samples,encoder->sample_rate,decoder->sample_rate,AV_ROUND_UP);if(n>0){resampleBuf.ensure(encoder->ch_layout.nb_channels,n,encoder->sample_fmt);int got=swr_convert(swr,resampleBuf.data,n,const_cast<const uint8_t**>(decoded->extended_data),decoded->nb_samples);require(got);if(got>0)writeToFifo(got);consume(false);}av_frame_unref(decoded);}};
  int rc;while((rc=av_read_frame(src,packet))>=0){if(!progress.update(src->pb?src->pb->bytes_read:0,totalBytes))throw std::runtime_error("Cancelled");if(packet->stream_index==index){if(mp3){require(avcodec_send_packet(decoder,packet));receive();}else{av_packet_rescale_ts(packet,stream->time_base,target->time_base);packet->stream_index=target->index;packet->pos=-1;require(av_interleaved_write_frame(dst,packet));}}av_packet_unref(packet);}if(rc!=AVERROR_EOF)require(rc);
  if(mp3){require(avcodec_send_packet(decoder,nullptr));receive();while(swr_get_delay(swr,decoder->sample_rate)>0){int n=av_rescale_rnd(swr_get_delay(swr,decoder->sample_rate),encoder->sample_rate,decoder->sample_rate,AV_ROUND_UP);if(n<=0)break;resampleBuf.ensure(encoder->ch_layout.nb_channels,n,encoder->sample_fmt);int got=swr_convert(swr,resampleBuf.data,n,nullptr,0);require(got);if(got>0)writeToFifo(got);else break;consume(false);}consume(true);require(avcodec_send_frame(encoder,nullptr));drain();}require(av_write_trailer(dst));progress.update(src->pb?src->pb->bytes_read:totalBytes,totalBytes,true);success=true;
 }catch(const std::exception&x){if(!e->ExceptionCheck())fail(e,x.what());}release();if(!success)unlink(out.c_str());return success;
}
