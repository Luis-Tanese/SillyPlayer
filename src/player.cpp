#include "player.h"
#include "crashhandler.h"
#include <QByteArray>
#include <QCryptographicHash>
#include <QDateTime>
#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QRegularExpression>
#include <QSaveFile>
#include <QSet>
#include <algorithm>
#include <cmath>
#include <cstring>
#include <stdexcept>

namespace {
int mpegAudioFrameSize(const unsigned char *p, quint32 *outMask) {
  const quint32 h = (quint32(p[0]) << 24) | (quint32(p[1]) << 16) | (quint32(p[2]) << 8) | quint32(p[3]);
  if ((h & 0xFFE00000u) != 0xFFE00000u) return -1;
  const int version = (h >> 19) & 3;
  const int layer = (h >> 17) & 3;
  const int brIdx = (h >> 12) & 0xF;
  const int srIdx = (h >> 10) & 3;
  const int padding = (h >> 9) & 1;
  if (version == 1 || layer == 0 || brIdx == 0 || brIdx == 15 || srIdx == 3) return -1;
  static constexpr int srTable[4][3] = {
      {11025, 12000, 8000}, // MPEG 2.5
      {0, 0, 0},
      {22050, 24000, 16000}, // MPEG 2
      {44100, 48000, 32000}, // MPEG 1
  };
  static constexpr int brMpeg1[4][15] = {
      {},
      {0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320},   // L3
      {0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384},  // L2
      {0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448}, // L1
  };
  static constexpr int brMpeg2[4][15] = {
      {},
      {0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160},       // L3
      {0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160},       // L2
      {0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256},  // L1
  };
  const int sr = srTable[version][srIdx];
  const int kbps = version == 3 ? brMpeg1[layer][brIdx] : brMpeg2[layer][brIdx];
  if (sr <= 0 || kbps <= 0) return -1;
  int size = 0;
  if (layer == 3) size = (12 * kbps * 1000 / sr + padding) * 4;
  else if (layer == 2 || version == 3) size = 144 * kbps * 1000 / sr + padding;
  else size = 72 * kbps * 1000 / sr + padding;
  if (size < 24 || size > 4096) return -1;
  if (outMask) *outMask = h & 0xFFFE0C00u;
  return size;
}

// recover local audio files with oversized/broken ID3v2 headers or >64KiB leading junk, or explain genuinely corrupt files
bool inspectAndRecoverLocalAudio(const QString &path, QString *repairedPath, QString *friendlyReason) {
  QFileInfo fi(path);
  if (!fi.isFile()) return false;
  if (fi.size() < 128) {
    *friendlyReason = "This audio file is empty or incomplete. Re-download or replace it.";
    return false;
  }
  QFile in(path);
  if (!in.open(QIODevice::ReadOnly)) return false;
  constexpr qint64 maxScan = 8 * 1024 * 1024;
  const QByteArray head = in.read(std::min<qint64>(fi.size(), maxScan));
  if (head.size() < 128) return false;
  const QByteArray trimmed = head.left(256).trimmed().toLower();
  if (trimmed.startsWith("<!doctype") || trimmed.startsWith("<html") ||
      trimmed.startsWith("<?xml") || trimmed.startsWith("{")) {
    *friendlyReason = "This file contains web page or text data instead of audio. Re-download or replace it.";
    return false;
  }
  const auto *bytes = reinterpret_cast<const unsigned char *>(head.constData());
  const int len = head.size();
  // look for a real container signature buried behind a broken ID3v2/padding prefix
  qint64 audioOffset = -1;
  QString recoveredExt;
  for (int i = 1; i + 12 <= len; ++i) {
    if (bytes[i] == 'f' && bytes[i + 1] == 'L' && bytes[i + 2] == 'a' && bytes[i + 3] == 'C') {
      audioOffset = i;
      recoveredExt = ".flac";
      break;
    }
    if (bytes[i] == 'O' && bytes[i + 1] == 'g' && bytes[i + 2] == 'g' && bytes[i + 3] == 'S') {
      audioOffset = i;
      recoveredExt = ".ogg";
      break;
    }
    if (bytes[i] == 0x1A && bytes[i + 1] == 0x45 && bytes[i + 2] == 0xDF && bytes[i + 3] == 0xA3) {
      audioOffset = i;
      recoveredExt = ".webm";
      break;
    }
    if (bytes[i] == 'R' && bytes[i + 1] == 'I' && bytes[i + 2] == 'F' && bytes[i + 3] == 'F' &&
        bytes[i + 8] == 'W' && bytes[i + 9] == 'A' && bytes[i + 10] == 'V' && bytes[i + 11] == 'E') {
      audioOffset = i;
      recoveredExt = ".wav";
      break;
    }
    if (i >= 4 && bytes[i] == 'f' && bytes[i + 1] == 't' && bytes[i + 2] == 'y' && bytes[i + 3] == 'p') {
      const quint32 boxSize = (quint32(bytes[i - 4]) << 24) | (quint32(bytes[i - 3]) << 16) |
                              (quint32(bytes[i - 2]) << 8) | quint32(bytes[i - 1]);
      if (boxSize >= 16 && boxSize <= 64 && i - 4 > 0) {
        audioOffset = i - 4;
        recoveredExt = ".m4a";
        break;
      }
    }
  }
  // otherwise scan for 3 consecutive valid MPEG audio frames past broken headers or >64KiB padding
  if (audioOffset < 0) {
    for (int i = 0; i + 12 <= len; ++i) {
      if (bytes[i] != 0xFF || (bytes[i + 1] & 0xE0) != 0xE0) continue;
      quint32 m1 = 0, m2 = 0, m3 = 0;
      const int s1 = mpegAudioFrameSize(bytes + i, &m1);
      if (s1 <= 0 || i + s1 + 4 > len) continue;
      const int s2 = mpegAudioFrameSize(bytes + i + s1, &m2);
      if (s2 <= 0 || m2 != m1) continue;
      if (i + s1 + s2 + 4 <= len) {
        const int s3 = mpegAudioFrameSize(bytes + i + s1 + s2, &m3);
        if (s3 <= 0 || m3 != m1) continue;
      }
      if (i > 0) {
        audioOffset = i;
        recoveredExt = ".mp3";
      }
      break;
    }
  }
  if (audioOffset <= 0 || fi.size() - audioOffset < 256) {
    *friendlyReason = "This audio file appears corrupted or incomplete (no playable audio frames found). Re-download or replace it.";
    return false;
  }
  const QByteArray key = QCryptographicHash::hash(
      QString("%1|%2|%3|%4").arg(fi.absoluteFilePath()).arg(fi.size()).arg(fi.lastModified().toMSecsSinceEpoch()).arg(audioOffset).toUtf8(),
      QCryptographicHash::Sha256).toHex().left(24);
  const QString dir = QDir::tempPath() + "/sillyplayer-recovered";
  QDir().mkpath(dir);
  const QString dest = dir + "/" + QString::fromLatin1(key) + recoveredExt;
  if (QFileInfo(dest).size() == fi.size() - audioOffset) {
    *repairedPath = dest;
    return true;
  }
  if (!in.seek(audioOffset)) return false;
  QSaveFile out(dest);
  if (!out.open(QIODevice::WriteOnly)) return false;
  while (!in.atEnd()) {
    const auto chunk = in.read(256 * 1024);
    if (chunk.isEmpty()) break;
    if (out.write(chunk) != chunk.size()) return false;
  }
  if (in.error() != QFileDevice::NoError || !in.atEnd()) return false;
  if (!out.commit()) return false;
  *repairedPath = dest;
  return true;
}
} // namespace

Player::Player(bool video, QObject *parent)
    : QObject(parent), videoEnabled(video) {
  volumeTimer.setSingleShot(true);
  volumeTimer.setTimerType(Qt::PreciseTimer);
  volumeTimer.setInterval(16);
  connect(&volumeTimer, &QTimer::timeout, this, &Player::flushVolume);
  speedTimer.setSingleShot(true);
  speedTimer.setInterval(64);
  connect(&speedTimer, &QTimer::timeout, this, &Player::flushSpeed);
  // mpv wakes the Qt thread for events
  // the timer is only a seek-timeout fallback, started only while pendingSeek is active
  timer.setInterval(1000);
  connect(&timer, &QTimer::timeout, this, &Player::poll);
  // abort stuck remote opens so online streams recover quickly instead of spinning forever
  remoteLoadTimer.setSingleShot(true);
  remoteLoadTimer.setInterval(20000);
  connect(&remoteLoadTimer, &QTimer::timeout, this, [this] {
    if (!loadingRemote || hasFile) return;
    loadingRemote = false;
    stalled = false;
    ++mediaGeneration;
    command({"stop"});
    err = QStringLiteral("Stream timed out while loading");
    emit changed();
    emit failed(false);
  });
  // align seekbar and clock updates to whole-second boundaries while visible and playing
  uiPositionTimer.setSingleShot(true);
  uiPositionTimer.setTimerType(Qt::CoarseTimer);
  connect(&uiPositionTimer, &QTimer::timeout, this, &Player::onUiPositionTick);
  fadeOutWakeTimer.setSingleShot(true);
  fadeOutWakeTimer.setTimerType(Qt::CoarseTimer);
  connect(&fadeOutWakeTimer, &QTimer::timeout, this, &Player::onFadeOutWake);
  fadeTimer.setInterval(25);
  connect(&fadeTimer, &QTimer::timeout, this, [this] {
    if (fadeClock.elapsed() >= fadeMilliseconds) { pausePlayback(); return; }
    fadeGain = std::max(0.0, 1.0 - double(fadeClock.elapsed()) / fadeMilliseconds);
    writeVolume();
  });
  transitionTimer.setInterval(33);
  connect(&transitionTimer, &QTimer::timeout, this, [this] {
    if (transitionMs <= 0 || !hasFile || pause || pausing()) { resetTransitionFade(); return; }
    const double halfFadeSec = std::clamp(transitionMs / 2000.0, 0.25, 4.0);
    if (fadingIn) {
      const double elapsedSec = double(transitionClock.elapsed()) / 1000.0;
      transitionGain = std::clamp(elapsedSec / halfFadeSec, 0.0, 1.0);
      writeVolume();
      if (elapsedSec >= halfFadeSec) {
        fadingIn = false;
        transitionGain = 1.0;
        transitionTimer.stop();
        writeVolume();
        scheduleTransitionFadeOut();
      }
      return;
    }
    if (fadingOut) {
      const double remaining = dur - livePos();
      if (remaining <= 0.0) {
        transitionGain = 0.0;
        writeVolume();
        transitionTimer.stop();
        return;
      }
      if (remaining > halfFadeSec) {
        fadingOut = false;
        transitionGain = 1.0;
        transitionTimer.stop();
        writeVolume();
        scheduleTransitionFadeOut();
        return;
      }
      transitionGain = std::clamp(remaining / halfFadeSec, 0.0, 1.0);
      writeVolume();
      return;
    }
    transitionTimer.stop();
  });
}
double Player::livePos() const {
  if (!hasFile) return 0.0;
  double p = anchorPos;
  if (anchorRunning && anchorClock.isValid())
    p += (double(anchorClock.elapsed()) / 1000.0) * playbackSpeed;
  if (dur > 0.0) p = std::clamp(p, 0.0, dur);
  else if (p < 0.0) p = 0.0;
  return p;
}
double Player::position() const {
  const double p = livePos();
  return pendingSeek ? seekTarget
                     : (resumePaused && heldPosition >= 0 ? heldPosition
                                                          : (p < resumeFloor ? resumeFloor : p));
}
double Player::transportPosition() const { return livePos(); }
int Player::positionSeconds() const { return int(std::floor(std::max(0.0, position()))); }
void Player::setAnchor(double seconds, bool confirmed) {
  if (!std::isfinite(seconds) || seconds < 0.0) seconds = 0.0;
  if (dur > 0.0) seconds = std::min(seconds, dur);
  pos = seconds;
  anchorPos = seconds;
  anchorClock.restart();
  if (confirmed) confirmedPos = std::max(confirmedPos, seconds);
  if (!pause && pos >= resumeFloor) resumeFloor = -1;
}
void Player::scheduleUiPositionTick() {
  if (!hasFile || pause || stalled || !uiVisible) {
    uiPositionTimer.stop();
    return;
  }
  const double cur = std::max(0.0, position());
  const double frac = cur - std::floor(cur);
  const double remSec = std::max(0.05, 1.0 - frac);
  const int delayMs = std::clamp(int(std::ceil((remSec / std::max(0.5, playbackSpeed)) * 1000.0)) + 15, 100, 1000);
  uiPositionTimer.start(delayMs);
}
void Player::updatePlaybackClock() {
  const bool shouldRun = hasFile && playbackRestarted && !pause && !stalled && !pendingSeek && !startAfterSpeed;
  if (shouldRun != anchorRunning) {
    if (anchorRunning) {
      anchorPos = livePos();
      pos = anchorPos;
    }
    anchorRunning = shouldRun;
    if (anchorRunning) anchorClock.restart();
  }
  scheduleUiPositionTick();
  scheduleTransitionFadeOut();
}
void Player::emitPositionSignals(bool force) {
  const double cur = position();
  const int curSec = int(std::floor(std::max(0.0, cur)));
  if (force || lastEmittedPos < 0.0 || std::abs(cur - lastEmittedPos) >= 0.005) {
    lastEmittedPos = cur;
    emit positionChanged();
  }
  if (force || curSec != lastEmittedSecond) {
    lastEmittedSecond = curSec;
    emit positionSecondChanged();
  }
}
void Player::setUiVisible(bool visible) {
  if (uiVisible == visible) return;
  uiVisible = visible;
  if (uiVisible) {
    if (hasFile) {
      requestPositionSync(true);
      emitPositionSignals(true);
    }
    updatePlaybackClock();
  } else {
    uiPositionTimer.stop();
  }
}
void Player::requestPositionSync(bool force) {
  if (!m || !hasFile || timePosInFlight) return;
  if (!force && syncClock.isValid() && syncClock.elapsed() < 10000) return;
  const int rc = mpv_get_property_async(m, AsyncTimePos | timePosSerial, "time-pos", MPV_FORMAT_DOUBLE);
  if (rc >= 0) {
    timePosInFlight = true;
    syncClock.restart();
  }
}
void Player::onUiPositionTick() {
  if (!hasFile || pause || stalled || !uiVisible) {
    uiPositionTimer.stop();
    return;
  }
  if (!pause && livePos() >= resumeFloor) resumeFloor = -1;
  emitPositionSignals(false);
  // resync anchor against mpv every 10s while visible so speed or device drift never accumulates
  if (!syncClock.isValid() || syncClock.elapsed() >= 10000) requestPositionSync(false);
  scheduleUiPositionTick();
}
void Player::onFadeOutWake() {
  if (transitionMs <= 0 || !hasFile || pause || stalled || pausing()) return;
  requestPositionSync(true);
  scheduleTransitionFadeOut();
}
QString Player::sourceSummary() const {
  if (sourcePath.isEmpty()) return QStringLiteral("none");
  if (sourcePath.startsWith("http://", Qt::CaseInsensitive) ||
      sourcePath.startsWith("https://", Qt::CaseInsensitive))
    return QStringLiteral("remote");
  const QString ext = QFileInfo(sourcePath).suffix().toLower();
  return ext.isEmpty() ? QStringLiteral("local") : (QStringLiteral("local .") + ext.left(10));
}
void Player::setMpvError(const char *op, int rc, const QString &extra) {
  const QString text = QString::fromUtf8(mpv_error_string(rc));
  err = text;
  QString detail = QStringLiteral("mpv %1: %2 (rc=%3, %4, hasFile=%5)")
                       .arg(QString::fromLatin1(op), text)
                       .arg(rc)
                       .arg(sourceSummary())
                       .arg(hasFile ? 1 : 0);
  if (!extra.isEmpty()) detail += QStringLiteral(" | ") + extra;
  else if (!backendError.isEmpty()) detail += QStringLiteral(" | ") + backendError.left(180);
  emit diagnosticError(detail);
}
bool Player::ensureMpv() {
  if (m) return true;
  m = mpv_create();
  if (!m) {
    err = "Cannot create mpv player";
    emit changed();
    return false;
  }
  for (auto pair :
       {qMakePair("config", "no"), qMakePair("terminal", "no"),
        qMakePair("load-scripts", "no"), qMakePair("osc", "no"),
        qMakePair("osd-level", "0"), qMakePair("sub-auto", "no"),
        qMakePair("cache-on-disk", "no"),
        qMakePair("input-default-bindings", "no"),
        qMakePair("input-vo-keyboard", "no"), qMakePair("ytdl", "no"),
        qMakePair("idle", "yes"), qMakePair("keep-open", "no"),
        qMakePair("audio-display", "no"), qMakePair("replaygain", "no"),
        qMakePair("ad-lavc-threads", "1"), qMakePair("vd-lavc-threads", "1"),
        qMakePair("demuxer-lavf-probesize", "524288"),
        qMakePair("demuxer-lavf-analyzeduration", "5"),
        qMakePair("volume-max", "300")})
    mpv_set_option_string(m, pair.first, pair.second);
  mpv_set_option_string(m, "vo", videoEnabled ? "libmpv" : "null");
  mpv_set_option_string(m, "vid", videoEnabled ? "auto" : "no");
  if (!videoEnabled) {
    // keep demuxer cache bounded so mpv reads in bursts without holding 5+ mib of heap during local playback
    mpv_set_option_string(m, "cache", "yes");
    mpv_set_option_string(m, "demuxer-max-bytes", "1536KiB");
    mpv_set_option_string(m, "demuxer-max-back-bytes", "512KiB");
    mpv_set_option_string(m, "cache-secs", "180");
    mpv_set_option_string(m, "audio-buffer", "0.5");
    mpv_set_option_string(m, "audio-client-name", "SillyPlayer");
#ifdef Q_OS_LINUX
    mpv_set_option_string(m, "pipewire-buffer", "200");
#endif
  }
  if (qEnvironmentVariableIsSet("SILLYPLAYER_TEST_AUDIO"))
    mpv_set_option_string(m, "ao", "null");
  int rc = mpv_initialize(m);
  if (rc < 0) {
    setMpvError("init", rc);
    CrashHandler::breadcrumb("mpv", QString("init failed rc=%1").arg(rc));
    mpv_terminate_destroy(m);
    m = nullptr;
    emit changed();
    return false;
  }
  // skip observing time-pos so mpv never wakes the Qt event loop on every audio frame
  mpv_observe_property(m, 0, "duration", MPV_FORMAT_DOUBLE);
  for (auto p : {"pause", "seekable", "paused-for-cache"})
    mpv_observe_property(m, 0, p, MPV_FORMAT_FLAG);
  mpv_request_log_messages(m, "error");
  // wakeups only post work to the owning Qt thread
  // coalesce callbacks while keeping acknowledgements responsive enough for smooth fades
  mpv_set_wakeup_callback(m, [](void *context) {
    auto self = static_cast<Player *>(context);
    if (!self->wakePending.exchange(true))
      QMetaObject::invokeMethod(self, [self] {
        self->wakePending = false;
        self->poll();
      }, Qt::QueuedConnection);
  }, this);
  volumeInFlight = volumeApplied = false;
  timePosInFlight = false;
  syncClock.invalidate();
  speedInFlight = filtersInFlight = 0;
  sentSpeed = 1;
  sentPitch = false;
  pitchFilterActive = false;
  writeVolume();
  applyAudioOutputProps();
  if (!eqFilter.isEmpty()) updateFilters();
  if (std::abs(playbackSpeed - 1.0) > 0.0001 || pitchFollows) flushSpeed();
  return true;
}
Player::~Player() { shutdown(); }
void Player::releaseBackend() {
  if (!m) return;
  stop();
  mpv_set_wakeup_callback(m, nullptr, nullptr);
  mpv_terminate_destroy(m);
  m = nullptr;
  ++asyncEpoch;
  ++timePosSerial;
  wakePending = false;
  volumeInFlight = volumeApplied = false;
  timePosInFlight = false;
  syncClock.invalidate();
  speedInFlight = filtersInFlight = 0;
  sentSpeed = 1;
  sentPitch = false;
  pitchFilterActive = false;
}
void Player::shutdown() {
  remoteLoadTimer.stop();
  loadingRemote = false;
  uiPositionTimer.stop();
  fadeOutWakeTimer.stop();
  fadeTimer.stop();
  transitionTimer.stop();
  volumeTimer.stop();
  speedTimer.stop();
  timer.stop();
  if (m) {
    mpv_set_wakeup_callback(m, nullptr, nullptr);
    mpv_terminate_destroy(m);
    m = nullptr;
  }
}
bool Player::command(const QStringList &args) {
  if (!m)
    return false;
  QList<QByteArray> bytes;
  for (auto &a : args)
    bytes << a.toUtf8();
  QList<const char *> pointers;
  for (auto &a : bytes)
    pointers << a.constData();
  pointers << nullptr;
  int rc = mpv_command(m, pointers.data());
  if (rc < 0) {
    const QString cmdLabel = args.isEmpty() ? QStringLiteral("cmd")
                           : args.size() >= 2 ? (args[0] + " " + args[1])
                                              : args[0];
    setMpvError(cmdLabel.toLatin1().constData(), rc);
    emit changed();
    return false;
  }
  return true;
}
void Player::load(const QString &path, const QString &audio,
                  const QVariantMap &headers, double resume, bool paused, bool fadeIn) {
  if (!ensureMpv())
    return;
  ++mediaGeneration;
  ++seekSerial;
  activeEntryId = 0;
  awaitingStartFile = true;
  sourcePath=path;
  sourceAudio=audio;
  sourceHeaders=headers;
  recoveryTried=false;
  resetFade();
  if (fadeIn && transitionMs > 0 && !paused) {
    transitionTimer.stop();
    fadingIn = false;
    pendingFadeIn = true;
    transitionGain = 0.0;
    writeVolume();
  } else {
    resetTransitionFade();
  }
  pendingSeek = false;
  if (!paused) emit wantsPlay();
  err.clear();
  backendError.clear();
  resumeAt = resume;
  resumePaused = paused;
  startAfterSpeed = false;
  heldPosition = paused ? resume : -1;
  resumeFloor = -1;
  pos = dur = 0;
  anchorPos = confirmedPos = 0;
  anchorRunning = false;
  playbackRestarted = false;
  ++timePosSerial;
  timePosInFlight = false;
  syncClock.invalidate();
  lastEmittedPos = -1.0;
  lastEmittedSecond = -1;
  const bool remote = path.startsWith("http://", Qt::CaseInsensitive) ||
                      path.startsWith("https://", Qt::CaseInsensitive);
  remoteLoadTimer.stop();
  loadingRemote = remote;
  canSeek = false;
  hasFile = false;
  stalled = remote;
  pause = true;
  timer.stop();
  uiPositionTimer.stop();
  fadeOutWakeTimer.stop();
  emit changed();
  emitPositionSignals(true);
  command({"set", "pause", "yes"});
  // a new file must never overtake debounced speed or volume writes; flush both before loadfile so the first frames match the new track
  speedTimer.stop();
  flushSpeed();
  volumeTimer.stop();
  flushVolume();
  loadMediaFile(path, audio, headers);
}
void Player::loadMediaFile(const QString &path, const QString &audio, const QVariantMap &headers) {
  const bool remote = path.startsWith("http://", Qt::CaseInsensitive) ||
                      path.startsWith("https://", Qt::CaseInsensitive);
  if (!videoEnabled) {
    // keep remote stream probe and readahead tight so online audio starts immediately without holding huge RAM
    mpv_set_property_string(m, "network-timeout", remote ? "12" : "60");
    mpv_set_property_string(m, "cache-secs", remote ? "15" : "300");
    mpv_set_property_string(m, "demuxer-lavf-probesize", remote ? "65536" : "524288");
    mpv_set_property_string(m, "demuxer-lavf-analyzeduration", remote ? "1" : "5");
    mpv_set_property_string(
        m, "stream-lavf-o",
        remote ? "reconnect=1,reconnect_streamed=1,reconnect_delay_max=2,seekable=1" : "");
  }
  QString ua;
  QList<QByteArray> h;
  for (auto i = headers.begin(); i != headers.end(); ++i) {
    if (i.key().compare("User-Agent", Qt::CaseInsensitive) == 0) {
      ua = i.value().toString();
      continue;
    }
    h << (i.key() + ": " + i.value().toString()).toUtf8();
  }
  const QByteArray uaBytes = ua.toUtf8();
  mpv_set_property_string(m, "user-agent", uaBytes.isEmpty() ? "SillyPlayer" : uaBytes.constData());
  QVector<mpv_node> headerValues(h.size());
  for (int i = 0; i < h.size(); ++i) {
    headerValues[i].format = MPV_FORMAT_STRING;
    headerValues[i].u.string = h[i].data();
  }
  mpv_node_list headerList{int(h.size()), headerValues.data(), nullptr};
  mpv_node headerNode{};
  headerNode.format = MPV_FORMAT_NODE_ARRAY;
  headerNode.u.list = &headerList;
  mpv_set_property(m, "http-header-fields", MPV_FORMAT_NODE, &headerNode);
  // a node map avoids comma escaping in signed stream URLs and works across loadfile API revisions
  QByteArray file = path.toUtf8(), audioBytes = audio.toUtf8();
  mpv_node values[4]{};
  char *keys[] = {const_cast<char *>("name"), const_cast<char *>("url"),
                  const_cast<char *>("flags"), const_cast<char *>("options")};
  values[0].format = MPV_FORMAT_STRING;
  values[0].u.string = const_cast<char *>("loadfile");
  values[1].format = MPV_FORMAT_STRING;
  values[1].u.string = file.data();
  values[2].format = MPV_FORMAT_STRING;
  values[2].u.string = const_cast<char *>("replace");
  mpv_node opts[1]{};
  opts[0].format = MPV_FORMAT_STRING;
  opts[0].u.string = audioBytes.data();
  char *optKeys[] = {const_cast<char *>("audio-file")};
  mpv_node_list optList{audio.isEmpty() ? 0 : 1, opts, optKeys};
  values[3].format = MPV_FORMAT_NODE_MAP;
  values[3].u.list = &optList;
  mpv_node_list list{4, values, keys};
  mpv_node node{};
  node.format = MPV_FORMAT_NODE_MAP;
  node.u.list = &list;
  int rc = mpv_command_node(m, &node, nullptr);
  if (rc < 0) {
    remoteLoadTimer.stop();
    loadingRemote = false;
    stalled = false;
    setMpvError("loadfile", rc);
    emit changed();
  } else if (remote) {
    remoteLoadTimer.start(20000);
  }
  CrashHandler::breadcrumb(videoEnabled ? "player.video" : "player.audio",
                           QString("load %1 rc=%2").arg(sourceSummary()).arg(rc));
}
void Player::play() {
  if (!hasFile)
    return;
  resetFade();
  // audio output latency can briefly produce timestamps older than the paused/seek position on resume
  // hold that anchor until real PTS catches up
  if (resumePaused) resumeFloor = position();
  resumePaused = false;
  heldPosition = -1;
  emit wantsPlay();
  if(speedInFlight || filtersInFlight || speedTimer.isActive()) {
    startAfterSpeed=true;
    speedTimer.stop();flushSpeed();return;
  }
  if (command({"set", "pause", "no"})) {
    pause = false;
    updatePlaybackClock();
    requestPositionSync(true);
    emit changed();
  }
}
void Player::pausePlayback() {
  heldPosition = position();
  if (anchorRunning) {
    anchorPos = livePos();
    pos = anchorPos;
    anchorRunning = false;
  }
  resumePaused = true;
  if (command({"set", "pause", "yes"})) pause = true;
  uiPositionTimer.stop();
  fadeOutWakeTimer.stop();
  resetFade();
  resetTransitionFade();
}
void Player::setPauseFade(bool enabled, int milliseconds) {
  fadeEnabled = enabled;
  fadeMilliseconds = std::clamp(milliseconds, 50, 5000);
  if (pausing()) pausePlayback();
}
void Player::setCrossfadeMs(int milliseconds) {
  transitionMs = std::clamp(milliseconds, 0, 8000);
  if (transitionMs == 0) resetTransitionFade();
  else scheduleTransitionFadeOut();
}
void Player::pauseWithFade() {
  if (!fadeEnabled || !hasFile || pause || effectiveVolume() <= 0) { pausePlayback(); return; }
  if (pausing()) return;
  fadeOutWakeTimer.stop();
  fadeGain = 1;
  fadeClock.restart();
  fadeTimer.start();
  emit changed();
}
void Player::writeVolume() {
  if (!m || volumeInFlight || volumeTimer.isActive()) return;
  const double output = effectiveVolume() * fadeGain * transitionGain;
  if (volumeApplied && std::abs(output - appliedVolume) < 0.000001) return;
  volumeTimer.start();
}
void Player::flushVolume() {
  if (!m || volumeInFlight) return;
  sentVolume = effectiveVolume() * fadeGain * transitionGain;
  if (volumeApplied && std::abs(sentVolume - appliedVolume) < 0.000001) return;
  // one request in flight: newer user volume/fade gain replaces pending work, never queues stale gain writes behind a resume or mute operation
  volumeInFlight = true;
  const int rc = mpv_set_property_async(m, AsyncVolume | asyncEpoch, "volume", MPV_FORMAT_DOUBLE, &sentVolume);
  if (rc < 0) {
    volumeInFlight = volumeApplied = false;
    setMpvError("set volume", rc);
    emit changed();
  }
}
void Player::resetFade() {
  const bool active = pausing();
  fadeTimer.stop();
  if (fadeGain != 1) { fadeGain = 1; writeVolume(); }
  if (active) emit changed();
}
void Player::resetTransitionFade() {
  transitionTimer.stop();
  fadeOutWakeTimer.stop();
  pendingFadeIn = false;
  fadingIn = false;
  fadingOut = false;
  if (transitionGain != 1.0) { transitionGain = 1.0; writeVolume(); }
}
void Player::startTransitionFadeIn() {
  if (transitionMs <= 0) { resetTransitionFade(); return; }
  fadeOutWakeTimer.stop();
  pendingFadeIn = false;
  fadingIn = true;
  fadingOut = false;
  transitionGain = 0.0;
  transitionClock.restart();
  transitionTimer.start();
  writeVolume();
}
void Player::scheduleTransitionFadeOut() {
  if (transitionMs <= 0 || !hasFile || pause || stalled || pausing() || pendingSeek || startAfterSpeed) {
    fadeOutWakeTimer.stop();
    if (fadingOut) {
      fadingOut = false;
      transitionTimer.stop();
      if (!fadingIn && !pendingFadeIn && transitionGain != 1.0) { transitionGain = 1.0; writeVolume(); }
    }
    return;
  }
  if (!std::isfinite(dur) || dur <= 0.0 || dur * 1000.0 <= transitionMs) {
    fadeOutWakeTimer.stop();
    return;
  }
  const double halfFadeSec = std::clamp(transitionMs / 2000.0, 0.25, 4.0);
  const double remaining = dur - livePos();
  if (remaining <= halfFadeSec) {
    fadeOutWakeTimer.stop();
    fadingIn = false;
    pendingFadeIn = false;
    fadingOut = true;
    transitionGain = std::clamp(remaining / halfFadeSec, 0.0, 1.0);
    writeVolume();
    if (!transitionTimer.isActive()) transitionTimer.start();
    return;
  }
  if (fadingOut) {
    fadingOut = false;
    transitionTimer.stop();
    if (!fadingIn && !pendingFadeIn && transitionGain != 1.0) {
      transitionGain = 1.0;
      writeVolume();
    }
  }
  const double wallToStartMs = ((remaining - halfFadeSec) / std::max(0.5, playbackSpeed)) * 1000.0;
  // wake 1s early to resync against mpv before ramping down volume
  int delayMs = 0;
  if (wallToStartMs > 1500.0) {
    fadeOutWakeTimer.setTimerType(Qt::CoarseTimer);
    delayMs = std::clamp(int(std::floor(wallToStartMs - 1000.0)), 100, 3600000);
  } else {
    fadeOutWakeTimer.setTimerType(Qt::PreciseTimer);
    delayMs = std::max(10, int(std::floor(wallToStartMs)) - 15);
  }
  fadeOutWakeTimer.start(delayMs);
}
void Player::toggle() {
  if (pause || pausing())
    play();
  else
    pauseWithFade();
}
void Player::seek(double seconds) {
  if (!m || !canSeek || dur <= 0 || !std::isfinite(seconds)) return;
  resetTransitionFade();
  seekTarget = std::clamp(seconds, 0.0, dur);
  resumeFloor = -1;
  setAnchor(seekTarget, false);
  anchorRunning = false;
  const auto target = QString::number(seekTarget, 'f', 6).toUtf8();
  const char *args[] = {"seek", target.constData(), "absolute+exact", nullptr};
  const int rc = mpv_command_async(m, ++seekSerial, args);
  if (rc < 0) { setMpvError("seek", rc); updatePlaybackClock(); }
  else { pendingSeek = true; seekStarted = false; if (resumePaused) heldPosition = seekTarget; seekClock.restart(); timer.start(); }
  emit changed();
  emitPositionSignals(true);
}
void Player::setVolume(double volume) {
  if (!std::isfinite(volume)) return;
  volume = std::clamp(volume, 0.0, 300.0);
  if (std::abs(vol - volume) < 0.000001) return;
  vol = volume;
  writeVolume();
  emit volumeChanged();
  emit effectiveVolumeChanged();
}
double Player::effectiveVolume() const {
  // combine master and per-song volume and cap total gain at 300% like mobile does
  return std::clamp(vol * songVolume / 100.0, 0.0, 300.0);
}
void Player::setTrackVolume(double percent) {
  if(!std::isfinite(percent)) return;
  percent=std::clamp(percent,0.0,300.0);
  if(std::abs(songVolume-percent)<0.000001) return;
  songVolume=percent;
  writeVolume();
  emit trackVolumeChanged();
  emit effectiveVolumeChanged();
}
void Player::updateFilters() {
  if (!m) return;
  // avoid spinning up a libavfilter graph and its thread pool at startup when eq is off and pitch has not been toggled
  // when pitch mode changes, the label change forces mpv to rebuild speed filters; pin lavfi to 1 thread
  QString filters;
  if (pitchFilterActive) {
    filters = QString("@pitch_%1:lavfi=[anull]:o=\"threads=1\"").arg(pitchFollows ? "follow" : "preserve");
    if (!eqFilter.isEmpty()) filters += "," + eqFilter;
  } else {
    filters = eqFilter;
  }
  const auto bytes = filters.toUtf8();
  const char *value = bytes.constData();
  const int rc = mpv_set_property_async(m, AsyncFilters | asyncEpoch, "af", MPV_FORMAT_STRING, &value);
  if(rc < 0) { setMpvError("set af", rc); emit changed(); }
  else ++filtersInFlight;
}
void Player::setSpeed(double speed, bool nightcore) {
  if (!std::isfinite(speed)) return;
  speed = std::clamp(speed, 0.5, 2.0);
  if (std::abs(playbackSpeed-speed)<0.0001 && pitchFollows==nightcore) return;
  if (anchorRunning) {
    anchorPos = livePos();
    pos = anchorPos;
    anchorClock.restart();
  }
  playbackSpeed = speed;
  pitchFollows = nightcore;
  scheduleUiPositionTick();
  scheduleTransitionFadeOut();
  if (m && !speedInFlight && !speedTimer.isActive()) speedTimer.start();
}
void Player::flushSpeed() {
  if(!m || speedInFlight) return;
  const bool pitchChanged = sentPitch != pitchFollows;
  const bool speedChanged = std::abs(sentSpeed - playbackSpeed) >= 0.0001;
  if (!pitchChanged && !speedChanged) return;
  sentPitch = pitchFollows;
  sentSpeed = playbackSpeed;
  int preserve = !sentPitch;
  auto submit = [this](const char *name, mpv_format format, void *value) {
    const int rc=mpv_set_property_async(m, AsyncSpeed | asyncEpoch, name, format, value);
    if(rc>=0) ++speedInFlight;
    else { setMpvError(name, rc); emit changed(); }
  };
  if(pitchChanged) {
    pitchFilterActive = true;
    submit("audio-pitch-correction",MPV_FORMAT_FLAG,&preserve);
  }
  submit("speed",MPV_FORMAT_DOUBLE,&sentSpeed);
  if(pitchChanged) updateFilters();
}
QVariantMap Player::bufferStats() const {
  QVariantMap result; if(!m) return result;
  for(const auto &name: {"demuxer-max-bytes","demuxer-max-back-bytes"}) {
    int64_t bytes=0;const auto property=QByteArray("options/")+name;
    if(mpv_get_property(m,property.constData(),MPV_FORMAT_INT64,&bytes)>=0) result[name]=qlonglong(bytes);
  }
  double seconds=0;if(mpv_get_property(m,"options/cache-secs",MPV_FORMAT_DOUBLE,&seconds)>=0) result["cache-secs"]=seconds;
  return result;
}
void Player::applyAudioOutputProps() {
  if (!m) return;
  const QByteArray dev = selectedAudioDevice.trimmed().isEmpty() ? QByteArray("auto") : selectedAudioDevice.toUtf8();
  const int devRc = mpv_set_property_string(m, "audio-device", dev.constData());
  if (devRc < 0) {
    emit diagnosticError(QStringLiteral("mpv audio-device: %1 (rc=%2)").arg(mpv_error_string(devRc)).arg(devRc));
  }
  const QByteArray rg = replayGain.toUtf8();
  const int rgRc = mpv_set_property_string(m, "replaygain", rg.constData());
  if (rgRc < 0) {
    emit diagnosticError(QStringLiteral("mpv replaygain: %1 (rc=%2)").arg(mpv_error_string(rgRc)).arg(rgRc));
  }
}

void Player::setReplayGainMode(const QString &mode) {
  const QString normalized = (mode == "track" || mode == "album") ? mode : QStringLiteral("no");
  if (replayGain == normalized) return;
  replayGain = normalized;
  if (m) {
    const QByteArray rg = replayGain.toUtf8();
    mpv_set_property_string(m, "replaygain", rg.constData());
  }
}

void Player::rebuildEqFilter() {
  QStringList filters;
  double peak = 0.0;
  if (eqEnabledState) {
    static constexpr int freqs[10] = {31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000};
    for (int i = 0; i < 10; ++i) {
      const double raw = eqGainsState.value(i).toDouble();
      if (!std::isfinite(raw)) continue;
      const double g = std::clamp(raw, -12.0, 12.0);
      if (std::abs(g) < 0.05) continue;
      peak = std::max(peak, g);
      filters << QString("equalizer=f=%1:t=o:w=1:g=%2").arg(freqs[i]).arg(g, 0, 'f', 2);
    }
  }
  const double bass = std::clamp(dspBassDb, -12.0, 12.0), treble = std::clamp(dspTrebleDb, -12.0, 12.0);
  if (std::abs(bass) >= 0.05) { peak += std::max(0.0, bass); filters << QString("equalizer=f=80:t=o:w=1.8:g=%1").arg(bass, 0, 'f', 2); }
  if (std::abs(treble) >= 0.05) { peak += std::max(0.0, treble); filters << QString("equalizer=f=10000:t=o:w=1.8:g=%1").arg(treble, 0, 'f', 2); }
  const double manualPreamp = std::clamp(dspPreampDb, -12.0, 12.0);
  const double netPreamp = std::clamp(manualPreamp - ((dspAutoPreamp && peak > 0.05) ? peak : 0.0), -24.0, 12.0);
  // keep the stereo output open so changing mono doesn't drop buffered audio
  if (dspMono) filters << "aformat=channel_layouts=mono" << "aformat=channel_layouts=stereo";
  QString nextFilter;
  if (!filters.isEmpty() || std::abs(manualPreamp) >= 0.05) {
    if (std::abs(netPreamp) >= 0.05) filters.prepend(QString("volume=%1dB").arg(QString::number(netPreamp, 'g', 4)));
    // add gentle lookahead limiter whenever total positive gain can clip PCM samples
    if (peak + netPreamp > 0.05) filters << "alimiter=limit=0.97:attack=5:release=50";
    if (!filters.isEmpty()) nextFilter = "lavfi=[" + filters.join(',') + "]:o=\"threads=1\"";
  }
  if (nextFilter == eqFilter) return;
  eqFilter = nextFilter;
  if (m) updateFilters();
}

void Player::setEq(bool enabled, const QVariantList &gains) {
  eqEnabledState = enabled;
  eqGainsState = gains;
  rebuildEqFilter();
}

void Player::setDsp(bool autoPreamp, double preampDb, double bassDb, double trebleDb, bool mono) {
  auto clampDb = [](double v) { return std::isfinite(v) ? std::clamp(v, -12.0, 12.0) : 0.0; };
  dspAutoPreamp = autoPreamp;
  dspPreampDb = clampDb(preampDb);
  dspBassDb = clampDb(bassDb);
  dspTrebleDb = clampDb(trebleDb);
  dspMono = mono;
  rebuildEqFilter();
}

QVariantList Player::audioDevices() const {
  QVariantList out{QVariantMap{{"name", "auto"}, {"description", "System default"}}};
  mpv_node node{};
  if (!m || mpv_get_property(m, "audio-device-list", MPV_FORMAT_NODE, &node) < 0) return out;
  if (node.format == MPV_FORMAT_NODE_ARRAY && node.u.list) {
    QSet<QString> seen{"auto"};
    for (int i = 0; i < node.u.list->num; ++i) {
      const auto &item = node.u.list->values[i];
      if (item.format != MPV_FORMAT_NODE_MAP || !item.u.list) continue;
      QString name, desc;
      for (int k = 0; k < item.u.list->num; ++k) {
        const auto &val = item.u.list->values[k];
        if (!item.u.list->keys[k] || val.format != MPV_FORMAT_STRING || !val.u.string) continue;
        if (std::strcmp(item.u.list->keys[k], "name") == 0) name = QString::fromUtf8(val.u.string);
        else if (std::strcmp(item.u.list->keys[k], "description") == 0) desc = QString::fromUtf8(val.u.string);
      }
      if (name.isEmpty() || seen.contains(name) || name.startsWith("alsa/dmix:") ||
          name.startsWith("alsa/plughw:") || name.startsWith("alsa/surround")) continue;
      seen.insert(name);
      out << QVariantMap{{"name", name}, {"description", desc.isEmpty() ? name : desc}};
    }
  }
  mpv_free_node_contents(&node);
  return out;
}

void Player::setAudioDevice(const QString &device) {
  const QString clean = device.trimmed().isEmpty() ? QString("auto") : device.trimmed();
  if (selectedAudioDevice == clean) return;
  selectedAudioDevice = clean;
  if (m) applyAudioOutputProps();
}
void Player::stop() {
  pausePlayback();
  remoteLoadTimer.stop();
  loadingRemote = false;
  startAfterSpeed=false;
  ++mediaGeneration;
  ++seekSerial;
  activeEntryId = 0;
  awaitingStartFile = false;
  pendingSeek = false;
  timer.stop();
  uiPositionTimer.stop();
  fadeOutWakeTimer.stop();
  command({"stop"});
  hasFile = false;
  pos = dur = resumeAt = 0;
  anchorPos = confirmedPos = 0;
  anchorRunning = false;
  playbackRestarted = false;
  ++timePosSerial;
  timePosInFlight = false;
  syncClock.invalidate();
  lastEmittedPos = -1.0;
  lastEmittedSecond = -1;
  heldPosition = resumeFloor = -1;
  canSeek = stalled = false;
  pause = true;
  resumePaused = true;
  err.clear();
  backendError.clear();
  emit changed();
  emitPositionSignals(true);
}
void Player::drainReleaseEvent(const mpv_event *e) {
  if (!e) return;
  const quint64 kind = e->reply_userdata & AsyncKindMask;
  const quint64 epoch = e->reply_userdata & ~AsyncKindMask;
  if (e->event_id == MPV_EVENT_SET_PROPERTY_REPLY) {
    if (epoch != asyncEpoch) return;
    if (kind == AsyncSpeed && speedInFlight > 0) --speedInFlight;
    else if (kind == AsyncFilters && filtersInFlight > 0) --filtersInFlight;
    else if (kind == AsyncVolume) {
      volumeInFlight = false;
      volumeApplied = e->error >= 0;
      if (volumeApplied) appliedVolume = sentVolume;
    }
  } else if (e->event_id == MPV_EVENT_GET_PROPERTY_REPLY && kind == AsyncTimePos && epoch == timePosSerial) {
    timePosInFlight = false;
  }
}
void Player::releaseMediaFile(int timeoutMs) {
  stop();
  sourcePath.clear();
  sourceAudio.clear();
  if (!m) return;
  // wait specifically for idle-active so the os file handle is closed before windows file replacement or trash
  QElapsedTimer wait;
  wait.start();
  bool reachedIdle = false;
  while (wait.elapsed() < timeoutMs) {
    int idle = 0;
    if (mpv_get_property(m, "idle-active", MPV_FORMAT_FLAG, &idle) >= 0 && idle) {
      reachedIdle = true;
      break;
    }
    auto *e = mpv_wait_event(m, 0.02);
    if (e && e->event_id != MPV_EVENT_NONE)
      drainReleaseEvent(e);
  }
  if (!reachedIdle) {
    int idle = 0;
    reachedIdle = mpv_get_property(m, "idle-active", MPV_FORMAT_FLAG, &idle) >= 0 && idle;
  }
  while (auto *e = mpv_wait_event(m, 0)) {
    if (e->event_id == MPV_EVENT_NONE) break;
    drainReleaseEvent(e);
  }
  // only invalidate unacknowledged replies after idle is reached so late replies cannot corrupt future counters
  if (reachedIdle) {
    if (volumeInFlight || speedInFlight || filtersInFlight) {
      ++asyncEpoch;
      volumeInFlight = false;
      volumeApplied = false;
      speedInFlight = filtersInFlight = 0;
    }
    if (timePosInFlight) {
      ++timePosSerial;
      timePosInFlight = false;
    }
  }
  syncClock.invalidate();
}
void Player::poll() {
  if (!m)
    return;
  bool dirty = false;
  bool posMoved = false;
  bool emitEnded = false;
  bool emitFailed = false;
  bool failedHadStarted = false;
  const quint64 startGen = mediaGeneration;
  while (auto e = mpv_wait_event(m, 0)) {
    if (e->event_id == MPV_EVENT_NONE)
      break;
    const quint64 replyKind = e->reply_userdata & AsyncKindMask;
    const quint64 replyEpoch = e->reply_userdata & ~AsyncKindMask;
    if (e->event_id == MPV_EVENT_SET_PROPERTY_REPLY && replyKind == AsyncSpeed) {
      if (replyEpoch != asyncEpoch) continue;
      if (speedInFlight > 0) --speedInFlight;
      if (e->error < 0) { setMpvError("async speed", e->error); dirty = true; }
      if (!speedInFlight && !emitEnded && !emitFailed) {
        if (sentPitch != pitchFollows || std::abs(sentSpeed - playbackSpeed) >= 0.0001) flushSpeed();
        else if (!startAfterSpeed && hasFile && resumePaused && canSeek) seek(position());
        else if (hasFile && !pause) { requestPositionSync(true); scheduleTransitionFadeOut(); }
      }
    } else if (e->event_id == MPV_EVENT_SET_PROPERTY_REPLY && replyKind == AsyncFilters) {
      if (replyEpoch != asyncEpoch) continue;
      if (filtersInFlight > 0) --filtersInFlight;
      if (e->error < 0) { setMpvError("async af", e->error); dirty = true; }
    } else if (e->event_id == MPV_EVENT_SET_PROPERTY_REPLY && replyKind == AsyncVolume) {
      if (replyEpoch != asyncEpoch) continue;
      volumeInFlight = false;
      volumeApplied = e->error >= 0;
      if (volumeApplied) {
        appliedVolume = sentVolume;
        if (!emitEnded && !emitFailed) writeVolume();
      } else {
        setMpvError("async volume", e->error);
        dirty = true;
      }
    } else if (e->event_id == MPV_EVENT_GET_PROPERTY_REPLY && replyKind == AsyncTimePos) {
      if (replyEpoch != timePosSerial) continue;
      timePosInFlight = false;
      if (e->error >= 0 && e->data && hasFile && !pendingSeek && !emitEnded && !emitFailed) {
        const auto p = static_cast<mpv_event_property *>(e->data);
        if (p->format == MPV_FORMAT_DOUBLE && p->data) {
          setAnchor(*static_cast<double *>(p->data), true);
          scheduleTransitionFadeOut();
          posMoved = true;
        }
      }
    } else if (e->event_id == MPV_EVENT_COMMAND_REPLY && e->reply_userdata == seekSerial && e->error < 0) {
      if (emitEnded || emitFailed) continue;
      pendingSeek = false; timer.stop(); heldPosition = -1; setMpvError("async seek", e->error); updatePlaybackClock(); requestPositionSync(true); dirty = true; posMoved = true;
    } else if (e->event_id == MPV_EVENT_SEEK) {
      if (pendingSeek && !emitEnded && !emitFailed) seekStarted = true;
    } else if (e->event_id == MPV_EVENT_PLAYBACK_RESTART) {
      if (emitEnded || emitFailed) continue;
      playbackRestarted = true;
      double actual = pos;
      if (mpv_get_property(m, "time-pos", MPV_FORMAT_DOUBLE, &actual) >= 0)
        setAnchor(actual, true);
      if (pendingSeek && seekStarted) {
        if (std::abs(pos - seekTarget) < 0.75) {
          pendingSeek = false;
          timer.stop();
          if (!resumePaused && pos < seekTarget) resumeFloor = seekTarget;
        }
        dirty = true;
      }
      updatePlaybackClock();
      posMoved = true;
    } else if (e->event_id == MPV_EVENT_LOG_MESSAGE) {
      if (emitFailed) continue;
      const auto message = static_cast<mpv_event_log_message *>(e->data);
      auto text = QString::fromUtf8(message->text).trimmed();
      // keep useful backend errors without exposing signed URLs in the UI
      text.replace(QRegularExpression("https?://[^\\s\\\"'<>]+"), "media stream");
      if (!text.isEmpty()) backendError = (backendError + " " + text).trimmed().right(800);
    } else if (e->event_id == MPV_EVENT_PROPERTY_CHANGE) {
      if (emitEnded || emitFailed) continue;
      auto p = static_cast<mpv_event_property *>(e->data);
      if (!p->data || !p->name)
        continue;
      if (p->format == MPV_FORMAT_DOUBLE) {
        double v = *static_cast<double *>(p->data);
        if (std::strcmp(p->name, "duration") == 0 && hasFile && std::isfinite(v) && v >= 0.0) {
          dur = v;
          scheduleTransitionFadeOut();
          dirty = true;
        }
      } else if (p->format == MPV_FORMAT_FLAG) {
        bool v = *static_cast<int *>(p->data);
        if (std::strcmp(p->name, "pause") == 0) {
          pause = v;
          updatePlaybackClock();
          if (!pause && hasFile) requestPositionSync(true);
          dirty = true;
        } else if (std::strcmp(p->name, "seekable") == 0) {
          canSeek = v;
          dirty = true;
        } else if (std::strcmp(p->name, "paused-for-cache") == 0) {
          stalled = v;
          updatePlaybackClock();
          if (!stalled && !pause && hasFile) requestPositionSync(true);
          dirty = true;
        }
      }
    } else if (e->event_id == MPV_EVENT_START_FILE) {
      auto start = static_cast<mpv_event_start_file *>(e->data);
      activeEntryId = start ? start->playlist_entry_id : 0;
      awaitingStartFile = false;
    } else if (e->event_id == MPV_EVENT_FILE_LOADED) {
      if (emitEnded || emitFailed) continue;
      remoteLoadTimer.stop();
      loadingRemote = false;
      stalled = false;
      hasFile = true;
      double loadedDur = 0.0;
      if (mpv_get_property(m, "duration", MPV_FORMAT_DOUBLE, &loadedDur) >= 0 && std::isfinite(loadedDur) && loadedDur >= 0.0)
        dur = loadedDur;
      int seekable = 0;
      mpv_get_property(m, "seekable", MPV_FORMAT_FLAG, &seekable);
      canSeek = seekable;
      if (resumeAt > 0) {
        command({"seek", QString::number(resumeAt), "absolute+exact"});
        setAnchor(resumeAt, false);
      } else {
        double initialPos = 0.0;
        if (mpv_get_property(m, "time-pos", MPV_FORMAT_DOUBLE, &initialPos) >= 0)
          setAnchor(initialPos, true);
        else
          setAnchor(0.0, false);
      }
      if(speedInFlight || filtersInFlight || volumeInFlight || speedTimer.isActive() || volumeTimer.isActive() || sentPitch!=pitchFollows || std::abs(sentSpeed-playbackSpeed)>=0.0001) {
        startAfterSpeed=true;
        speedTimer.stop();
        flushSpeed();
        volumeTimer.stop();
        flushVolume();
      } else {
        command({"set", "pause", resumePaused ? "yes" : "no"});
        pause = resumePaused;
        if (!resumePaused && pendingFadeIn) startTransitionFadeIn();
      }
      updatePlaybackClock();
      if (!resumePaused && !startAfterSpeed) requestPositionSync(true);
      emit loadedFile();
      dirty = true;
      posMoved = true;
      if (mediaGeneration != startGen) {
        // reschedule drain because edge-triggered mpv wakeups may not re-fire after early break
        QMetaObject::invokeMethod(this, [this] { poll(); }, Qt::QueuedConnection);
        break;
      }
    } else if (e->event_id == MPV_EVENT_END_FILE) {
      if (emitEnded || emitFailed) continue;
      auto end = static_cast<mpv_event_end_file *>(e->data);
      // ignore stale end-of-file events from a replaced playlist entry so a queued EOF never skips the newly loaded song
      if (awaitingStartFile ||
          (activeEntryId > 0 && end && end->playlist_entry_id > 0 && end->playlist_entry_id != activeEntryId)) {
        continue;
      }
      activeEntryId = 0;
      // keep the remote load watchdog armed when replace loadfile stops the outgoing item
      if (!(end->reason == MPV_END_FILE_REASON_STOP && loadingRemote)) {
        remoteLoadTimer.stop();
        loadingRemote = false;
        stalled = false;
      }
      resetFade();
      // keep pendingFadeIn armed when replace loadfile stops the outgoing song
      if (!(end->reason == MPV_END_FILE_REASON_STOP && pendingFadeIn))
        resetTransitionFade();
      const bool hadStarted = hasFile && (confirmedPos > 0.05 || livePos() > 0.05);
      pendingSeek = false;
      timer.stop();
      uiPositionTimer.stop();
      fadeOutWakeTimer.stop();
      resumeFloor = -1;
      hasFile = false;
      pause = true;
      anchorRunning = false;
      playbackRestarted = false;
      anchorPos = confirmedPos = pos = 0.0;
      ++timePosSerial;
      timePosInFlight = false;
      dirty = true;
      posMoved = true;
      if (end->reason == MPV_END_FILE_REASON_ERROR) {
        if (end->error == MPV_ERROR_UNKNOWN_FORMAT && !hadStarted && !recoveryTried &&
            !sourcePath.startsWith("http://", Qt::CaseInsensitive) &&
            !sourcePath.startsWith("https://", Qt::CaseInsensitive)) {
          recoveryTried = true;
          QString repaired, friendly;
          if (inspectAndRecoverLocalAudio(sourcePath, &repaired, &friendly)) {
            err.clear();
            backendError.clear();
            activeEntryId = 0;
            awaitingStartFile = true;
            loadMediaFile(repaired, sourceAudio, sourceHeaders);
            continue;
          }
          const QString rawErr = backendError.isEmpty()
                                     ? QString::fromUtf8(mpv_error_string(end->error))
                                     : QString::fromUtf8(mpv_error_string(end->error)) + ": " + backendError;
          setMpvError("end-file", end->error, friendly.isEmpty() ? backendError.left(180) : friendly);
          err = friendly.isEmpty() ? rawErr : (friendly + " (" + rawErr + ")");
          emitFailed = true;
          failedHadStarted = hadStarted;
          continue;
        }
        setMpvError("end-file", end->error);
        if (!backendError.isEmpty()) err += ": " + backendError;
        CrashHandler::breadcrumb(videoEnabled ? "player.video" : "player.audio",
                                 QString("end-file error rc=%1 %2").arg(end->error).arg(sourceSummary()));
        emitFailed = true;
        failedHadStarted = hadStarted;
      } else if (end->reason == MPV_END_FILE_REASON_EOF) {
        emitEnded = true;
      }
    }
  }
  if (mediaGeneration == startGen && !emitEnded && !emitFailed) {
    if(hasFile && startAfterSpeed && !speedInFlight && !filtersInFlight && !volumeInFlight && !speedTimer.isActive() && !volumeTimer.isActive() && sentPitch==pitchFollows && std::abs(sentSpeed-playbackSpeed)<0.0001) {
      startAfterSpeed=false;
      command({"set","pause",resumePaused?"yes":"no"});
      pause = resumePaused;
      if (!resumePaused && pendingFadeIn) startTransitionFadeIn();
      updatePlaybackClock();
      if (!resumePaused) requestPositionSync(true);
      dirty = true;
    }
    if (pendingSeek && seekClock.elapsed() > 5000) {
      pendingSeek = false; timer.stop(); heldPosition = -1; err = "Seek timed out";
      emit diagnosticError(QStringLiteral("mpv seek timed out (%1, hasFile=%2)").arg(sourceSummary()).arg(hasFile ? 1 : 0));
      updatePlaybackClock(); requestPositionSync(true); dirty = true; posMoved = true;
    }
  }
  if (dirty)
    emit changed();
  if (posMoved && (uiVisible || dirty))
    emitPositionSignals(dirty);
  // emit ended or failed after draining so replacement loads never inherit stale queue events
  if (mediaGeneration == startGen) {
    if (emitFailed) emit failed(failedHadStarted);
    else if (emitEnded) emit ended();
  }
}
