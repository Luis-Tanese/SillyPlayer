#include "youtubedownload.h"
#include "extraction.h"
#include "online.h"
#include "platformfiles.h"
#include "processutils.h"
#include "source.h"
#include "thumbnailurls.h"
#include <QBuffer>
#include <QDir>
#include <QFileInfo>
#include <QImage>
#include <QImageReader>
#include <QNetworkRequest>
#include <QProcess>
#include <QRegularExpression>
#include <QTimer>
#include <QUrl>
#include <QUuid>
#include <QtConcurrent>
#include <taglib/attachedpictureframe.h>
#include <taglib/fileref.h>
#include <taglib/flacfile.h>
#include <taglib/flacpicture.h>
#include <taglib/id3v2tag.h>
#include <taglib/mp4coverart.h>
#include <taglib/mp4file.h>
#include <taglib/mp4tag.h>
#include <taglib/mpegfile.h>
#include <taglib/opusfile.h>
#include <taglib/tpropertymap.h>
#include <taglib/vorbisfile.h>
#include <taglib/xiphcomment.h>

namespace {
constexpr qint64 kProbeBytes = 256 * 1024;
constexpr qint64 kSliceBytes = 512 * 1024;
constexpr qint64 kMaxCoverBytes = 8 * 1024 * 1024;
constexpr qint64 kMaxAudioBytes = 2LL * 1024 * 1024 * 1024;
constexpr qint64 kMaxProbeFallbackBytes = 64LL * 1024 * 1024;
constexpr qsizetype kMaxFfmpegErrBytes = 16 * 1024;
constexpr qint64 kFfmpegTimeoutMs = 120 * 1000;
constexpr int kParallelWorkers = 6;
constexpr int kMaxSliceRetries = 3;

bool writeTagsAndCover(const QString &path, const QVariantMap &meta, const QString &comment,
                       const QByteArray &coverJpeg) {
  auto ref = taggedFile(path);
  if (ref.isNull() || !ref.file() || ref.file()->readOnly()) return false;
  auto props = ref.file()->properties();
  auto setProp = [&](const char *key, const QString &val) {
    const QString trimmed = val.trimmed();
    if (!trimmed.isEmpty())
      props.replace(key, TagLib::String(trimmed.toStdString(), TagLib::String::UTF8));
  };
  setProp("TITLE", meta.value("title").toString());
  setProp("ARTIST", meta.value("artist").toString());
  setProp("ALBUM", meta.value("album").toString());
  setProp("ALBUMARTIST", meta.value("albumArtist").toString());
  if (meta.value("year").toInt() > 0)
    setProp("DATE", QString::number(meta.value("year").toInt()));
  if (meta.value("trackNumber").toInt() > 0)
    setProp("TRACKNUMBER", QString::number(meta.value("trackNumber").toInt()));
  if (meta.value("discNumber").toInt() > 0)
    setProp("DISCNUMBER", QString::number(meta.value("discNumber").toInt()));
  setProp("COMMENT", comment);
  ref.file()->setProperties(props);

  if (!coverJpeg.isEmpty()) {
    TagLib::ByteVector data(coverJpeg.constData(), coverJpeg.size());
    if (auto *mp3 = dynamic_cast<TagLib::MPEG::File *>(ref.file())) {
      auto *tag = mp3->ID3v2Tag(true);
      tag->removeFrames("APIC");
      auto *pic = new TagLib::ID3v2::AttachedPictureFrame;
      pic->setType(TagLib::ID3v2::AttachedPictureFrame::FrontCover);
      pic->setMimeType("image/jpeg");
      pic->setPicture(data);
      tag->addFrame(pic);
    } else if (auto *mp4 = dynamic_cast<TagLib::MP4::File *>(ref.file())) {
      TagLib::MP4::CoverArtList covers;
      covers.append(TagLib::MP4::CoverArt(TagLib::MP4::CoverArt::JPEG, data));
      mp4->tag()->setItem("covr", TagLib::MP4::Item(covers));
    } else if (auto *opus = dynamic_cast<TagLib::Ogg::Opus::File *>(ref.file())) {
      if (auto *tag = opus->tag()) {
        tag->removeAllPictures();
        auto *pic = new TagLib::FLAC::Picture;
        pic->setType(TagLib::FLAC::Picture::FrontCover);
        pic->setMimeType("image/jpeg");
        pic->setData(data);
        tag->addPicture(pic);
      }
    } else if (auto *vorbis = dynamic_cast<TagLib::Ogg::Vorbis::File *>(ref.file())) {
      if (auto *tag = vorbis->tag()) {
        tag->removeAllPictures();
        auto *pic = new TagLib::FLAC::Picture;
        pic->setType(TagLib::FLAC::Picture::FrontCover);
        pic->setMimeType("image/jpeg");
        pic->setData(data);
        tag->addPicture(pic);
      }
    }
  }
  return ref.save();
}

bool moveAudioToDestination(const QString &src, const QString &dst, QString *errOut) {
  const QString err = replaceAudioFile(src, dst);
  if (err.isEmpty()) return true;
  // only fall back to cross-device copy when dst does not exist so EACCES/EEXIST never wipes an existing file
  if (QFileInfo::exists(dst)) {
    if (errOut) *errOut = err;
    return false;
  }
  const QFileInfo dstInfo(dst);
  const QString tmpPath = dstInfo.dir().filePath(
      "." + dstInfo.fileName() + ".part-" + QUuid::createUuid().toString(QUuid::WithoutBraces).left(8));
  if (QFile::copy(src, tmpPath)) {
    if (QFile::rename(tmpPath, dst)) {
      QFile::remove(src);
      return true;
    }
    QFile::remove(tmpPath);
    if (errOut) *errOut = QStringLiteral("Destination file already exists or could not be moved into place");
    return false;
  }
  QFile::remove(tmpPath);
  if (errOut) *errOut = err;
  return false;
}
} // namespace

QString YouTubeDownload::safeFilename(const QString &title, const QString &videoId,
                                      const QString &jobId, const QString &ext) {
  QString clean = title;
  clean.replace(QRegularExpression("[\\x00-\\x1f\\x7f/\\\\:*?\"<>|]"), "_");
  clean = clean.trimmed();
  clean.remove(QRegularExpression("^[.\\s]+|[.\\s]+$"));
  // cap title to 100 unicode chars so deep windows folders stay safely below MAX_PATH
  if (clean.size() > 100) clean = clean.left(100).trimmed();
  if (clean.isEmpty() || clean == "." || clean == "..") clean = QStringLiteral("Audio");

  QString cleanId = videoId;
  cleanId.replace(QRegularExpression("[^A-Za-z0-9_-]"), "");
  cleanId = cleanId.left(24);
  const QString shortJob = jobId.left(8);
  QString stem = clean;
  if (!cleanId.isEmpty()) stem += " [" + cleanId + "]";
  if (!shortJob.isEmpty()) stem += " " + shortJob;
  return stem + "." + ext;
}

YouTubeDownload::YouTubeDownload(ExtractionService *extraction, bool useUploaderAsArtist, QObject *parent)
    : QObject(parent), extraction(extraction), useUploaderAsArtist(useUploaderAsArtist) {}

YouTubeDownload::~YouTubeDownload() {
  done = true;
  cancelFlag->store(true);
  if (extractionToken && extraction) {
    extraction->cancel(extractionToken);
    extractionToken = 0;
  }
  abortNetwork();
  if (postWatcher && postWatcher->isRunning()) postWatcher->waitForFinished();
  if (cleanupStageOnPostFinish) {
    cleanupStageOnPostFinish = false;
    QDir(stage).removeRecursively();
  }
  if (outputFile.isOpen()) outputFile.close();
}

void YouTubeDownload::start(const QVariantMap &value, bool useCache) {
  job = value;
  stage = job["destination"].toString() + "/.sillyplayer/" + job["id"].toString();
  if (!QDir().mkpath(stage)) {
    failOrFallback("Cannot create download staging directory", false);
    return;
  }
  emit updated({{"state", "Resolving"}, {"progress", -1}, {"error", ""}, {"stage", ""}});
  requestExtraction(useCache);
}

void YouTubeDownload::requestExtraction(bool useCache) {
  const QString url = job["url"].toString();
  if (useCache) {
    const auto hit = extraction->cached(url);
    if (!hit.isEmpty()) {
      beginTransfer(hit);
      return;
    }
  }
  extractionToken = extraction->request(
      url,
      [this](const QVariantMap &details, const QString &message, bool) {
        extractionToken = 0;
        if (done) return;
        if (!message.isEmpty()) {
          if (message.contains("Live streams", Qt::CaseInsensitive))
            failOrFallback(message, false);
          else
            failOrFallback(message, true);
          return;
        }
        beginTransfer(details);
      },
      false);
}

void YouTubeDownload::beginTransfer(const QVariantMap &details) {
  ++transferGen;
  completedSliceSet.clear();
  extractedDetails = details;
  QString audioUrl = details.value("url").toString();
  QString ext = details.value("ext").toString().toLower();
  qint64 filesize = details.value("filesize").toLongLong();
  QVariantMap hdrs = details.value("http_headers").toMap();

  for (const auto &v : details.value("requested_formats").toList()) {
    const auto f = v.toMap();
    if (f.value("acodec").toString() != "none" && Source::http(f.value("url").toString())) {
      audioUrl = f.value("url").toString();
      if (!f.value("ext").toString().isEmpty()) ext = f.value("ext").toString().toLower();
      if (f.value("filesize").toLongLong() > 0) filesize = f.value("filesize").toLongLong();
      if (!f.value("http_headers").toMap().isEmpty()) hdrs = f.value("http_headers").toMap();
      break;
    }
  }

  if (!Source::http(audioUrl) || details.value("protocol").toString().contains("m3u8", Qt::CaseInsensitive)) {
    failOrFallback("Stream requires yt-dlp", true);
    return;
  }

  // merge freshly discovered metadata unless this job preserves spotify tags
  auto source = job["source"].toMap();
  if (!source.value("preserveMetadata").toBool()) {
    source["musicMetadata"] = Online::musicMetadata(details, useUploaderAsArtist);
    for (const auto &key : {"id", "provider", "uploader", "title", "webpage_url"})
      if (details.contains(key)) source[key] = details[key];
  } else if (details.contains("webpage_url")) {
    source["audioSourceUrl"] = details["webpage_url"];
  }
  job["source"] = source;
  if (!source.value("preserveMetadata").toBool() && !details.value("title").toString().isEmpty())
    job["title"] = details.value("title").toString();
  if (!details.value("id").toString().isEmpty())
    job["videoId"] = details.value("id").toString();

  streamUrl = audioUrl;
  streamExt = (ext == "webm" || ext == "m4a" || ext == "mp4" || ext == "ogg" || ext == "opus")
                  ? (ext == "mp4" ? QStringLiteral("m4a") : ext)
                  : QStringLiteral("webm");
  userAgent = hdrs.value("User-Agent").toString();
  if (userAgent.isEmpty()) userAgent = QStringLiteral("Mozilla/5.0");

  outputFile.setFileName(stage + "/source." + streamExt);
  if (!outputFile.open(QIODevice::ReadWrite | QIODevice::Truncate)) {
    failOrFallback("Cannot write download file: " + outputFile.errorString(), false);
    return;
  }

  if (!net) net = new QNetworkAccessManager(this);

  // fetch cover art concurrently while audio slices transfer so post-processing has zero network wait
  const QString spThumb = source.value("thumbnail").toString();
  QStringList coverCandidates;
  if (!spThumb.isEmpty() && source.value("preserveMetadata").toBool())
    coverCandidates << spThumb;
  for (const auto &c : details.value("thumbnailCandidates").toStringList())
    if (!coverCandidates.contains(c)) coverCandidates << c;
  if (coverCandidates.isEmpty()) {
    const QString vid = details.value("id").toString();
    coverCandidates = thumbnailCandidates(details.value("thumbnail").toString(), vid);
  }
  coverDone = coverCandidates.isEmpty();
  if (!coverDone) startCoverFetch(coverCandidates, 0);

  slicesDone = false;
  receivedBytes = 0;
  totalBytes = filesize;
  progressClock.start();
  emit updated({{"state", "Active"}, {"progress", 0}, {"source", source}, {"title", job["title"]}, {"videoId", job["videoId"]}});

  if (totalBytes > 0) {
    if (totalBytes > kMaxAudioBytes) {
      failOrFallback("Audio file exceeds maximum supported size", false);
      return;
    }
    if (!outputFile.resize(totalBytes)) {
      failOrFallback("Cannot allocate download file: " + outputFile.errorString(), false);
      return;
    }
    startParallelSlices(0, totalBytes);
  } else {
    runProbe();
  }
}

void YouTubeDownload::startCoverFetch(const QStringList &candidates, int attempt) {
  if (done || attempt >= candidates.size()) {
    coverDone = true;
    checkTransferComplete();
    return;
  }
  const QUrl url(candidates[attempt]);
  if (url.scheme() != "https" && url.scheme() != "http") {
    startCoverFetch(candidates, attempt + 1);
    return;
  }
  QNetworkRequest req(url);
  req.setTransferTimeout(3000);
  req.setAttribute(QNetworkRequest::RedirectPolicyAttribute, QNetworkRequest::NoLessSafeRedirectPolicy);
  const quint64 gen = transferGen;
  auto *reply = net->get(req);
  coverReply = reply;
  connect(reply, &QNetworkReply::readyRead, reply, [reply] {
    if (reply->bytesAvailable() > kMaxCoverBytes) reply->abort();
  });
  connect(reply, &QNetworkReply::finished, this, [this, reply, candidates, attempt, gen] {
    if (coverReply == reply) coverReply = nullptr;
    const bool stale = (done || gen != transferGen);
    const bool ok = !stale && reply->error() == QNetworkReply::NoError;
    const QByteArray raw = ok ? reply->readAll() : QByteArray();
    reply->deleteLater();
    if (stale) return;
    if (!ok || raw.isEmpty() || raw.size() > kMaxCoverBytes) {
      startCoverFetch(candidates, attempt + 1);
      return;
    }
    // decode and scale to clean jpeg
    QBuffer buf;
    buf.setData(raw);
    buf.open(QIODevice::ReadOnly);
    QImageReader reader(&buf);
    const QSize sz = reader.size();
    if (!sz.isValid() || sz.width() > 8192 || sz.height() > 8192) {
      startCoverFetch(candidates, attempt + 1);
      return;
    }
    if (sz.width() > 1200 || sz.height() > 1200)
      reader.setScaledSize(sz.scaled(1200, 1200, Qt::KeepAspectRatio));
    const QImage img = reader.read();
    if (img.isNull()) {
      startCoverFetch(candidates, attempt + 1);
      return;
    }
    QByteArray out;
    QBuffer outBuf(&out);
    outBuf.open(QIODevice::WriteOnly);
    if (img.save(&outBuf, "JPEG", 90)) {
      coverJpeg = out;
      coverDone = true;
      checkTransferComplete();
    } else {
      startCoverFetch(candidates, attempt + 1);
    }
  });
}

void YouTubeDownload::runProbe() {
  QNetworkRequest req{QUrl(streamUrl)};
  req.setRawHeader("User-Agent", userAgent.toUtf8());
  req.setRawHeader("Accept-Encoding", "identity");
  req.setRawHeader("Range", "bytes=0-" + QByteArray::number(kProbeBytes - 1));
  req.setTransferTimeout(12000);
  req.setAttribute(QNetworkRequest::RedirectPolicyAttribute, QNetworkRequest::NoLessSafeRedirectPolicy);
  const quint64 gen = transferGen;
  auto *reply = net->get(req);
  activeReplies.insert(reply);
  connect(reply, &QNetworkReply::readyRead, this, [this, reply, gen] {
    if (done || gen != transferGen) return;
    const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
    const qint64 cap = (status == 206) ? kProbeBytes : kMaxProbeFallbackBytes;
    if (reply->bytesAvailable() > cap) reply->abort();
  });
  connect(reply, &QNetworkReply::finished, this, [this, reply, gen] {
    activeReplies.remove(reply);
    const bool stale = (done || gen != transferGen);
    const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
    const auto err = reply->error();
    const QByteArray cr = reply->rawHeader("Content-Range");
    const QByteArray data = (!stale && err == QNetworkReply::NoError) ? reply->readAll() : QByteArray();
    reply->deleteLater();
    if (stale) return;
    if (status == 403 || status == 410) {
      handleTransferAuthError(status);
      return;
    }
    if (err != QNetworkReply::NoError || (status != 200 && status != 206) || data.isEmpty()) {
      failOrFallback("Audio probe failed", true);
      return;
    }
    if (!outputFile.seek(0) || outputFile.write(data) != data.size()) {
      failOrFallback("Cannot write downloaded audio", false);
      return;
    }
    receivedBytes = data.size();
    if (status == 200) {
      totalBytes = data.size();
      slicesDone = true;
      emit updated({{"state", "Active"}, {"progress", 100}});
      checkTransferComplete();
      return;
    }
    static const QRegularExpression rx("^bytes 0-([0-9]+)/([0-9]+)$");
    const auto m = rx.match(QString::fromLatin1(cr));
    if (!m.hasMatch()) {
      failOrFallback("Invalid range response", true);
      return;
    }
    bool okEnd = false, okTotal = false;
    const qint64 probeEnd = m.captured(1).toLongLong(&okEnd);
    const qint64 total = m.captured(2).toLongLong(&okTotal);
    if (!okEnd || !okTotal || probeEnd + 1 != data.size() || total <= 0 || probeEnd >= total) {
      failOrFallback("Truncated audio probe", true);
      return;
    }
    if (total > kMaxAudioBytes) {
      failOrFallback("Audio file exceeds maximum supported size", false);
      return;
    }
    totalBytes = total;
    if (receivedBytes >= totalBytes) {
      slicesDone = true;
      emit updated({{"state", "Active"}, {"progress", 100}});
      checkTransferComplete();
      return;
    }
    if (!outputFile.resize(totalBytes)) {
      failOrFallback("Cannot allocate download file", false);
      return;
    }
    startParallelSlices(probeEnd + 1, totalBytes);
  });
}

void YouTubeDownload::startParallelSlices(qint64 startOffset, qint64 totalLength) {
  slices.clear();
  nextSlice = 0;
  completedSliceSet.clear();
  for (qint64 cursor = startOffset; cursor < totalLength; cursor += kSliceBytes) {
    const qint64 end = qMin(totalLength - 1, cursor + kSliceBytes - 1);
    slices.append(Slice{cursor, end, 0});
  }
  if (slices.isEmpty()) {
    slicesDone = true;
    checkTransferComplete();
    return;
  }
  pumpSlices();
}

void YouTubeDownload::pumpSlices() {
  while (!done && activeReplies.size() < kParallelWorkers && nextSlice < slices.size()) {
    launchSlice(nextSlice++);
  }
}

void YouTubeDownload::launchSlice(int sliceIdx) {
  if (done || sliceIdx < 0 || sliceIdx >= slices.size()) return;
  const auto &sl = slices[sliceIdx];
  const quint64 gen = transferGen;
  const qint64 expected = sl.end - sl.start + 1;
  QNetworkRequest req{QUrl(streamUrl)};
  req.setRawHeader("User-Agent", userAgent.toUtf8());
  req.setRawHeader("Accept-Encoding", "identity");
  req.setRawHeader("Range", "bytes=" + QByteArray::number(sl.start) + "-" + QByteArray::number(sl.end));
  req.setTransferTimeout(15000);
  req.setAttribute(QNetworkRequest::RedirectPolicyAttribute, QNetworkRequest::NoLessSafeRedirectPolicy);
  auto *reply = net->get(req);
  activeReplies.insert(reply);
  auto chunkBuf = std::make_shared<QByteArray>();
  chunkBuf->reserve(int(expected));

  connect(reply, &QNetworkReply::readyRead, this, [this, reply, sliceIdx, chunkBuf, expected, gen] {
    if (done || gen != transferGen || sliceIdx < 0 || sliceIdx >= slices.size()) return;
    const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
    if (status != 0 && status != 206) {
      reply->abort();
      return;
    }
    const QByteArray bytes = reply->readAll();
    if (bytes.isEmpty()) return;
    if (chunkBuf->size() + bytes.size() > expected) {
      receivedBytes = qMax<qint64>(0, receivedBytes - chunkBuf->size());
      chunkBuf->clear();
      reply->abort();
      return;
    }
    chunkBuf->append(bytes);
    receivedBytes += bytes.size();
    if (totalBytes > 0 && progressClock.elapsed() >= 100) {
      progressClock.restart();
      const double pct = qBound(0.0, 100.0 * double(receivedBytes) / double(totalBytes), 100.0);
      emit updated({{"state", "Active"}, {"progress", pct}});
    }
  });

  connect(reply, &QNetworkReply::finished, this, [this, reply, sliceIdx, chunkBuf, expected, gen] {
    activeReplies.remove(reply);
    const bool stale = (done || gen != transferGen || sliceIdx < 0 || sliceIdx >= slices.size());
    const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
    const auto err = reply->error();
    const QByteArray cr = reply->rawHeader("Content-Range");
    const QByteArray tail = (!stale && err == QNetworkReply::NoError && status == 206) ? reply->readAll() : QByteArray();
    reply->deleteLater();
    if (stale) return;

    auto &sl = slices[sliceIdx];
    bool sizeOverflow = false;
    if (!tail.isEmpty()) {
      if (chunkBuf->size() + tail.size() > expected) {
        sizeOverflow = true;
      } else {
        chunkBuf->append(tail);
        receivedBytes += tail.size();
      }
    }

    bool rangeValid = false;
    if (status == 206) {
      static const QRegularExpression crRx("^bytes ([0-9]+)-([0-9]+)/([0-9]+)$");
      const auto m = crRx.match(QString::fromLatin1(cr));
      if (m.hasMatch()) {
        bool okS = false, okE = false, okT = false;
        const qint64 rStart = m.captured(1).toLongLong(&okS);
        const qint64 rEnd = m.captured(2).toLongLong(&okE);
        const qint64 rTotal = m.captured(3).toLongLong(&okT);
        rangeValid = okS && okE && okT && rStart == sl.start && rEnd == sl.end &&
                     (totalBytes <= 0 || rTotal == totalBytes) && rEnd < rTotal;
      }
    }

    if (err == QNetworkReply::NoError && status == 206 && rangeValid && !sizeOverflow && chunkBuf->size() == expected) {
      if (completedSliceSet.contains(sliceIdx)) {
        pumpSlices();
        return;
      }
      if (!outputFile.seek(sl.start) || outputFile.write(*chunkBuf) != expected) {
        failOrFallback("Cannot write downloaded audio: " + outputFile.errorString(), false);
        return;
      }
      completedSliceSet.insert(sliceIdx);
      if (completedSliceSet.size() >= slices.size()) {
        slicesDone = true;
        emit updated({{"state", "Active"}, {"progress", 100}});
        checkTransferComplete();
      } else {
        pumpSlices();
      }
      return;
    }

    // roll back accounted bytes for the failed slice before retrying
    receivedBytes = qMax<qint64>(0, receivedBytes - chunkBuf->size());
    if (status == 403 || status == 410) {
      handleTransferAuthError(status);
      return;
    }
    if (sl.retries < kMaxSliceRetries) {
      ++sl.retries;
      QTimer::singleShot(250 * sl.retries, this, [this, sliceIdx, gen] {
        if (!done && gen == transferGen && sliceIdx >= 0 && sliceIdx < slices.size())
          launchSlice(sliceIdx);
      });
      return;
    }
    failOrFallback("Audio transfer interrupted", true);
  });
}

void YouTubeDownload::handleTransferAuthError(int statusCode) {
  ++transferGen;
  abortNetwork();
  if (outputFile.isOpen()) outputFile.close();
  if (!refreshedOnce) {
    refreshedOnce = true;
    extraction->invalidate(job["url"].toString(), true);
    requestExtraction(false);
    return;
  }
  failOrFallback("HTTP " + QString::number(statusCode), true);
}

void YouTubeDownload::checkTransferComplete() {
  if (done || !slicesDone || !coverDone) return;
  if (!outputFile.flush() || outputFile.error() != QFileDevice::NoError) {
    const QString err = outputFile.errorString();
    outputFile.close();
    failOrFallback("Cannot flush downloaded audio: " + err, false);
    return;
  }
  outputFile.close();
  runPostProcess();
}

void YouTubeDownload::runPostProcess() {
  if (done) return;
  emit updated({{"state", "Post-processing"}, {"progress", -1}});

  const QString kind = job["kind"].toString();
  const QString inputPath = outputFile.fileName();
  const QString stageDir = stage;
  const QString destDir = job["destination"].toString();
  const QString jobId = job["id"].toString();
  const QString videoId = job["videoId"].toString();
  const QString ffmpegPath = Online::tool("ffmpeg");
  const QVariantMap source = job["source"].toMap();
  const bool preserveMeta = source.value("preserveMetadata").toBool();
  const QVariantMap meta = source.value("musicMetadata").toMap();
  const QString comment =
      preserveMeta
          ? (source.value("spotifyUrl").toString() + " · " + source.value("audioSourceUrl", job["url"]).toString())
          : (source.value("webpage_url", job["url"]).toString() + " · Uploader: " +
             source.value("uploader", "Unknown").toString() + " · Original title: " +
             source.value("title", job["title"]).toString());
  const QString fileTitle = meta.value("title", job["title"]).toString();
  const QString ext = streamExt;
  const QByteArray cover = coverJpeg;
  auto cancelled = cancelFlag;

  postWatcher = new QFutureWatcher<QVariantMap>(this);
  connect(postWatcher, &QFutureWatcher<QVariantMap>::finished, this, [this] {
    const auto res = postWatcher->result();
    postWatcher->deleteLater();
    postWatcher = nullptr;
    if (done) {
      if (cleanupStageOnPostFinish) {
        cleanupStageOnPostFinish = false;
        QDir(stage).removeRecursively();
      }
      return;
    }
    if (res.value("ok").toBool()) {
      done = true;
      QDir(stage).removeRecursively();
      emit finished("Completed", res.value("path").toString(), {});
    } else {
      failOrFallback(res.value("error").toString(), res.value("fallback").toBool());
    }
  });

  postWatcher->setFuture(QtConcurrent::run(
      [kind, inputPath, stageDir, destDir, jobId, videoId, ffmpegPath, meta, comment,
       fileTitle, ext, cover, cancelled]() -> QVariantMap {
        if (cancelled->load()) return {{"ok", false}, {"error", "Cancelled"}, {"fallback", false}};

        QString finalExt = ext;
        QString stagedOut = inputPath;
        bool needFfmpeg = false;
        QStringList ffArgs;

        if (kind == "MP3") {
          finalExt = QStringLiteral("mp3");
          stagedOut = stageDir + "/audio.mp3";
          needFfmpeg = true;
          ffArgs << "-v" << "error" << "-y" << "-i" << inputPath
                 << "-vn" << "-c:a" << "libmp3lame" << "-q:a" << "0" << stagedOut;
        } else if (ext == "webm") {
          // stream-copy opus out of webm into ogg opus so TagLib can embed tags and cover art cleanly
          finalExt = QStringLiteral("opus");
          stagedOut = stageDir + "/audio.opus";
          needFfmpeg = true;
          ffArgs << "-v" << "error" << "-y" << "-i" << inputPath
                 << "-vn" << "-c:a" << "copy" << stagedOut;
        }

        if (needFfmpeg) {
          if (ffmpegPath.isEmpty())
            return {{"ok", false}, {"error", "ffmpeg unavailable"}, {"fallback", true}};
          QProcess proc;
          configureToolProcess(&proc, true);
          // send stdout to null device and drain stderr continuously so ffmpeg can never block on a full pipe
          proc.setStandardOutputFile(QProcess::nullDevice());
          proc.start(ffmpegPath, ffArgs);
          if (!proc.waitForStarted(5000))
            return {{"ok", false}, {"error", "Cannot start ffmpeg"}, {"fallback", true}};
          proc.closeReadChannel(QProcess::StandardOutput);
          QByteArray errTail;
          auto drainErr = [&] {
            const QByteArray chunk = proc.readAllStandardError();
            if (chunk.isEmpty()) return;
            errTail.append(chunk);
            if (errTail.size() > kMaxFfmpegErrBytes)
              errTail = errTail.right(kMaxFfmpegErrBytes);
          };
          QElapsedTimer ffClock;
          ffClock.start();
          while (!proc.waitForFinished(150)) {
            drainErr();
            if (cancelled->load()) {
              terminateGroup(&proc, true);
              proc.waitForFinished(1000);
              drainErr();
              return {{"ok", false}, {"error", "Cancelled"}, {"fallback", false}};
            }
            if (ffClock.elapsed() >= kFfmpegTimeoutMs) {
              terminateGroup(&proc, true);
              proc.waitForFinished(1000);
              drainErr();
              return {{"ok", false}, {"error", "Audio packaging timed out"}, {"fallback", true}};
            }
          }
          drainErr();
          if (proc.exitStatus() != QProcess::NormalExit || proc.exitCode() != 0 ||
              !QFileInfo(stagedOut).isFile() || QFileInfo(stagedOut).size() <= 0) {
            const QString err = QString::fromUtf8(errTail).trimmed();
            return {{"ok", false}, {"error", err.isEmpty() ? "Audio packaging failed" : err}, {"fallback", true}};
          }
        }

        if (cancelled->load()) return {{"ok", false}, {"error", "Cancelled"}, {"fallback", false}};

        const bool tagged = writeTagsAndCover(stagedOut, meta, comment, cover);
        if (!tagged) {
          qWarning("YouTubeDownload: failed to write tags/cover for %s", qPrintable(stagedOut));
        }

        if (cancelled->load()) return {{"ok", false}, {"error", "Cancelled"}, {"fallback", false}};

        QString destName = YouTubeDownload::safeFilename(fileTitle, videoId, jobId, finalExt);
        QString destPath = destDir + "/" + destName;
        if (QFileInfo::exists(destPath)) {
          const QString fullSuffix = jobId.isEmpty() ? QStringLiteral("copy") : jobId;
          const int dot = destName.lastIndexOf('.');
          destPath = destDir + "/" + destName.left(dot) + "-" + fullSuffix + "." + finalExt;
        }

        QString moveErr;
        if (!moveAudioToDestination(stagedOut, destPath, &moveErr))
          return {{"ok", false}, {"error", "Cannot save audio file: " + moveErr}, {"fallback", false}};
        if (!QFileInfo(destPath).isFile() || QFileInfo(destPath).size() <= 0)
          return {{"ok", false}, {"error", "Download did not produce a verified output file"}, {"fallback", false}};

        QVariantMap okRes{{"ok", true}, {"path", destPath}};
        if (!tagged) okRes["tagWarning"] = QStringLiteral("Metadata or cover art could not be written");
        return okRes;
      }));
}

void YouTubeDownload::abortNetwork() {
  if (coverReply) {
    coverReply->disconnect(this);
    coverReply->abort();
    coverReply->deleteLater();
    coverReply = nullptr;
  }
  const auto replies = activeReplies;
  activeReplies.clear();
  for (auto *r : replies) {
    r->disconnect(this);
    r->abort();
    r->deleteLater();
  }
}

void YouTubeDownload::failOrFallback(const QString &reason, bool allowFallback) {
  if (done) return;
  done = true;
  ++transferGen;
  cancelFlag->store(true);
  abortNetwork();
  if (outputFile.isOpen()) outputFile.close();
  if (allowFallback) {
    emit fallbackToYtDlp(reason);
  } else {
    emit finished("Failed", {}, reason);
  }
}

void YouTubeDownload::stop(const QString &state) {
  if (done) return;
  done = true;
  ++transferGen;
  cancelFlag->store(true);
  if (extractionToken && extraction) {
    extraction->cancel(extractionToken);
    extractionToken = 0;
  }
  abortNetwork();
  if (outputFile.isOpen()) outputFile.close();
  if (state == "Cancelled") {
    // defer stage cleanup when post-process is still running so ffmpeg never loses its folder mid-write
    if (postWatcher && postWatcher->isRunning())
      cleanupStageOnPostFinish = true;
    else
      QDir(stage).removeRecursively();
  }
  emit finished(state, {}, {});
}
