#include "processutils.h"
#include "directtransfer.h"
#include "online.h"
#include "source.h"
#include <QDir>
#include <QJsonDocument>
#include <QSaveFile>
#include <QRegularExpression>
#include <QTimer>
#include <QUuid>
#include <utility>

DirectTransfer::DirectTransfer(QObject *parent):QObject(parent) {}
DirectTransfer::~DirectTransfer() {
  if (auto *r = std::exchange(reply, nullptr)) { r->disconnect(this); r->abort(); r->deleteLater(); }
  if (probe && probe->state()!=QProcess::NotRunning) { probe->kill(); probe->waitForFinished(1000); }
}
void DirectTransfer::start(const QVariantMap &value) {
  job=value;
  stage=job["destination"].toString()+"/.sillyplayer/"+job["id"].toString();
  if (!Source::http(job["url"].toString())) { complete("Failed",{},"Use an HTTP or HTTPS audio file URL without embedded credentials"); return; }
  if (!QDir().mkpath(stage)) { complete("Failed",{},"Cannot create download staging directory"); return; }
  file.setFileName(stage+"/payload.part");
  QFile saved(stage+"/resume.json");
  if (saved.open(QIODevice::ReadOnly)) checkpoint=QJsonDocument::fromJson(saved.readAll()).toVariant().toMap();
  expectedTotalBytes = checkpoint["url"]==job["url"] ? checkpoint.value("totalBytes", -1).toLongLong() : -1;
  continuations = 0;
  request(true);
}
void DirectTransfer::request(bool resume) {
  accepted=false; restartPending=false; failure.clear();
  expectedChunkBytes=-1; responseStatus=0;
  offset=resume && checkpoint["url"]==job["url"] && !checkpoint["validator"].toString().isEmpty() ? QFileInfo(file).size() : 0;
  if (offset<=0) { offset=0; expectedTotalBytes=-1; }
  QNetworkRequest req(QUrl(job["url"].toString()));
  req.setTransferTimeout(30000); // inactivity, never the total length of a song
  req.setMaximumRedirectsAllowed(8);
  req.setAttribute(QNetworkRequest::RedirectPolicyAttribute,QNetworkRequest::NoLessSafeRedirectPolicy);
  req.setRawHeader("User-Agent","SillyPlayer/0.6");
  req.setRawHeader("Accept-Encoding","identity");
  if (offset>0) {
    req.setRawHeader("Range","bytes="+QByteArray::number(offset)+"-");
    req.setRawHeader("If-Range",checkpoint["validator"].toByteArray());
  }
  if (!network) network = new QNetworkAccessManager(this);
  reply=network->get(req);
  reply->setReadBufferSize(512*1024);
  auto current=reply;
  connect(current,&QNetworkReply::readyRead,this,&DirectTransfer::drain);
  connect(current,&QNetworkReply::finished,this,[this,current] {
    if (done) return;
    drain();
    const auto error=current->error();
    const QString message=current->errorString();
    if (reply==current) reply=nullptr;
    current->deleteLater();
    bool writeErr = false;
    QString writeErrMsg;
    if (file.isOpen()) {
      if (!file.flush() || file.error() != QFileDevice::NoError) {
        writeErr = true;
        writeErrMsg = file.errorString();
      }
      file.close();
    }
    if (restartPending) { checkpoint.clear(); expectedTotalBytes=-1; continuations=0; request(false); return; }
    if (!failure.isEmpty()) { complete("Failed",{},failure); return; }
    if (error!=QNetworkReply::NoError || !accepted) {
      complete("Failed",{},"Audio transfer failed: "+message); return;
    }
    if (writeErr) {
      complete("Failed",{},"Cannot write audio: "+writeErrMsg); return;
    }
    const qint64 actualSize=QFileInfo(file).size();
    const qint64 chunkReceived=actualSize-offset;
    if (actualSize<=0) { complete("Failed",{},"Server returned an empty audio file"); return; }
    if (expectedChunkBytes>=0 && chunkReceived!=expectedChunkBytes) {
      complete("Failed",{},"Audio transfer ended before receiving the declared byte range"); return;
    }
    if (expectedTotalBytes>0) {
      if (actualSize>expectedTotalBytes) {
        complete("Failed",{},"Audio transfer exceeded declared total size"); return;
      }
      if (actualSize<expectedTotalBytes) {
        // server returned a valid partial range shorter than the full file, continue fetching contiguous ranges
        if (responseStatus==206 && chunkReceived>0 &&
            !checkpoint["validator"].toString().isEmpty() && continuations<256) {
          ++continuations;
          request(true);
          return;
        }
        complete("Failed",{},"Audio transfer ended incomplete"); return;
      }
    }
    validate();
  });
  emit updated({{"state","Active"},{"progress",-1},{"receivedBytes",offset},{"totalBytes",expectedTotalBytes>0 ? expectedTotalBytes : 0},{"error",""},{"stage",""}});
}
bool DirectTransfer::acceptHeaders() {
  if (accepted) return true;
  const int status=reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
  if (!status || (status>=300 && status<400)) return false;
  responseStatus=status;
  auto reject=[this](const QString &message) { failure=message; reply->abort(); return false; };
  if (offset>0 && (status==416 || status==206)) {
    const auto match=QRegularExpression("^bytes ([0-9]+)-([0-9]+)/([0-9]+|\\*)$").match(QString::fromLatin1(reply->rawHeader("Content-Range")));
    const auto validator=checkpoint["validator"].toByteArray();
    const bool matchingValidator=validator==reply->rawHeader(checkpoint["header"].toByteArray());
    bool rangeOk=false;
    qint64 start=-1, end=-1, total=-1;
    if (status==206 && match.hasMatch() && matchingValidator) {
      bool okStart=false, okEnd=false, okTotal=false;
      start=match.captured(1).toLongLong(&okStart);
      end=match.captured(2).toLongLong(&okEnd);
      const QString totalStr=match.captured(3);
      if (totalStr!="*") total=totalStr.toLongLong(&okTotal);
      bool hasLen=false;
      const qint64 contentLen=reply->header(QNetworkRequest::ContentLengthHeader).toLongLong(&hasLen);
      const qint64 rangeLen=(okStart && okEnd && end>=start) ? (end-start+1) : -1;
      rangeOk=okStart && okEnd && okTotal && start==offset && end>=start && total>end &&
              (expectedTotalBytes<=0 || total==expectedTotalBytes) &&
              (!hasLen || contentLen==rangeLen);
    }
    if (status==416 || !rangeOk) {
      if (restarted || continuations>0) return reject("Server returned an unsafe partial audio response");
      restarted=true; restartPending=true; reply->abort(); return false;
    }
    expectedChunkBytes=end-start+1;
    expectedTotalBytes=total;
  }
  if (status!=200 && status!=206) return reject(status==401 || status==403 ? "This audio URL requires authorization or is unavailable (HTTP "+QString::number(status)+")" : "Audio URL returned HTTP "+QString::number(status));
  if (status==206 && offset==0) return reject("Unexpected partial audio response");
  if (status==200) {
    offset=0; // if-Range unsupported or resource changed: restart safely otherwise goes kaboom
    continuations=0;
    bool hasLen=false;
    const qint64 contentLen=reply->header(QNetworkRequest::ContentLengthHeader).toLongLong(&hasLen);
    if (hasLen && contentLen<=0) return reject("Server returned an empty audio response");
    expectedChunkBytes=hasLen ? contentLen : -1;
    expectedTotalBytes=hasLen ? contentLen : -1;
  }
  const QByteArray type=reply->header(QNetworkRequest::ContentTypeHeader).toByteArray().toLower();
  const QString extension=QFileInfo(reply->url().path()).suffix().toLower();
  if (type.startsWith("text/") || type.contains("html") || type.contains("json") || type.contains("mpegurl") || type.contains("dash+xml") || type.contains("scpls") ||
      QStringList{"m3u","m3u8","pls","mpd"}.contains(extension) || reply->hasRawHeader("icy-name") || reply->hasRawHeader("icy-metaint"))
    return reject("Use a finite audio file URL; web pages, playlists and radio streams are unsupported");
  if (!file.open(QIODevice::WriteOnly | (offset>0 ? QIODevice::Append : QIODevice::Truncate))) return reject("Cannot write download: "+file.errorString());
  QByteArray validator=reply->rawHeader("ETag"), header="ETag";
  if (validator.startsWith("W/")) validator.clear();
  if (validator.isEmpty()) { header="Last-Modified"; validator=reply->rawHeader(header); }
  checkpoint={{"url",job["url"]},{"header",QString::fromLatin1(header)},{"validator",QString::fromLatin1(validator)}};
  if (expectedTotalBytes>0) checkpoint["totalBytes"]=expectedTotalBytes;
  QSaveFile saved(stage+"/resume.json");
  if (!saved.open(QIODevice::WriteOnly) || saved.write(QJsonDocument::fromVariant(checkpoint).toJson())<0 || !saved.commit()) return reject("Cannot save download checkpoint");
  suggestedName=QFileInfo(reply->url().path()).fileName();
  const QString disposition=QString::fromLatin1(reply->rawHeader("Content-Disposition"));
  auto match=QRegularExpression("filename\\*\\s*=\\s*UTF-8''([^;]+)",QRegularExpression::CaseInsensitiveOption).match(disposition);
  if (match.hasMatch()) suggestedName=QUrl::fromPercentEncoding(match.captured(1).trimmed().toLatin1());
  else {
    match=QRegularExpression("filename\\s*=\\s*(?:\"([^\"]+)\"|([^;]+))",QRegularExpression::CaseInsensitiveOption).match(disposition);
    if (match.hasMatch()) suggestedName=match.captured(1).isEmpty() ? match.captured(2).trimmed() : match.captured(1);
  }
  accepted=true;
  return true;
}
void DirectTransfer::drain() {
  if (done || !reply || restartPending || !failure.isEmpty() || !acceptHeaders()) return;
  while (reply->bytesAvailable()>0) {
    const auto bytes=reply->read(128*1024);
    if (bytes.isEmpty()) break;
    if (file.write(bytes)!=bytes.size()) { failure="Cannot write audio: "+file.errorString(); reply->abort(); return; }
    if (expectedChunkBytes>=0 && (file.pos()-offset)>expectedChunkBytes) {
      failure="Server sent more audio bytes than declared"; reply->abort(); return;
    }
  }
  bool known=false;
  const auto remaining=reply->header(QNetworkRequest::ContentLengthHeader).toLongLong(&known);
  const auto total=expectedTotalBytes>0 ? expectedTotalBytes : (known && remaining>0 ? offset+remaining : 0);
  const auto received=file.pos();
  if (progressClock.isValid() && progressClock.elapsed()<100 && received!=total) return;
  progressClock.start();
  emit updated({{"state","Active"},{"receivedBytes",received},{"totalBytes",total},{"progress",total>0 ? qMin(100.0,100.0*received/total) : -1.0}});
}
void DirectTransfer::validate() {
  emit updated({{"state","Post-processing"},{"progress",-1},{"stage","Checking audio"}});
  probe=new QProcess(this);
  configureToolProcess(probe);
  connect(probe,&QProcess::errorOccurred,this,[this](auto error) {
    if (error==QProcess::FailedToStart) complete("Failed",{},"Cannot start bundled ffprobe to verify audio");
  });
  connect(probe,qOverload<int,QProcess::ExitStatus>(&QProcess::finished),this,[this](int code,QProcess::ExitStatus status) {
    if (done) return;
    const auto info=QJsonDocument::fromJson(probe->readAllStandardOutput()).toVariant().toMap();
    bool audio=false, video=false;
    QString codec;
    for (const auto &value:info["streams"].toList()) {
      const auto stream=value.toMap();
      if (stream["codec_type"]=="audio") { audio=true; codec=stream["codec_name"].toString(); }
      if (stream["codec_type"]=="video" && !stream["disposition"].toMap()["attached_pic"].toBool()) video=true;
    }
    const auto format=info["format"].toMap()["format_name"].toString().split(',');
    QString ext;
    if (format.contains("mp3")) ext="mp3";
    else if (format.contains("flac")) ext="flac";
    else if (format.contains("ogg") && (codec=="opus" || codec=="vorbis" || codec=="flac")) ext=codec=="opus" ? "opus" : "ogg";
    else if (format.contains("wav")) ext="wav";
    else if (format.contains("aac")) ext="aac";
    else if (format.contains("mov") && QStringList{"aac","alac","mp3"}.contains(codec)) ext="m4a";
    if (status!=QProcess::NormalExit || code!=0 || !audio || video || ext.isEmpty()) { complete("Failed",{},"The downloaded file is not a supported audio file (web pages, video and streams are unsupported)"); return; }
    QString name=suggestedName;
    name.replace(QRegularExpression("[\\x00-\\x1f\\x7f/\\\\:*?\"<>|]"),"_");
    name=name.trimmed();
    name.remove(QRegularExpression("^[.\\s]+|[.\\s]+$"));
    if (name.isEmpty() || name=="." || name=="..") name="Audio download";
    const auto suffix=QFileInfo(name).suffix();
    if (!suffix.isEmpty()) name.chop(suffix.size()+1);
    name=name.left(120).trimmed();
    if (name.isEmpty()) name="Audio download";
    static const QRegularExpression reservedRx(
        R"(^(?:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])$)",
        QRegularExpression::CaseInsensitiveOption);
    if (reservedRx.match(name.section('.', 0, 0).trimmed()).hasMatch()) name="_"+name;
    QString path=job["destination"].toString()+"/"+name+"."+ext;
    if (QFile::exists(path)) path=job["destination"].toString()+"/"+name+" "+job["id"].toString()+"."+ext;
    if (!QFile::rename(file.fileName(),path)) { complete("Failed",{},"Cannot save verified audio file without overwriting an existing file"); return; }
    complete("Completed",path);
  });
  probe->start(Online::tool("ffprobe"),{"-v","error","-show_format","-show_streams","-of","json",file.fileName()});
  QTimer::singleShot(15000,probe,[this] {
    if (!done && probe->state()!=QProcess::NotRunning) { probe->kill(); complete("Failed",{},"Audio verification timed out"); }
  });
}
void DirectTransfer::stop(const QString &state) {
  if (done) return;
  done=true; // abort signals must not accidentally validate an incomplete file
  if (auto *r = std::exchange(reply, nullptr)) { r->disconnect(this); r->abort(); r->deleteLater(); }
  if (probe) probe->kill();
  if (file.isOpen()) { file.flush(); file.close(); }
  if (state=="Cancelled") QDir(stage).removeRecursively();
  emit finished(state,{},{});
}
void DirectTransfer::complete(const QString &state,const QString &path,const QString &error) {
  if (done) return;
  done=true;
  file.close();
  if (state=="Completed" || state=="Cancelled") QDir(stage).removeRecursively();
  emit finished(state,path,error);
}
