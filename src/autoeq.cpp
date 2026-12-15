#include "autoeq.h"
#include <QDateTime>
#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QNetworkReply>
#include <QNetworkRequest>
#include <QRegularExpression>
#include <QUrl>
#include <algorithm>
#include <cmath>

namespace {
constexpr double kEqFreqs[10] = {31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000};
constexpr auto kAutoEqBase = "https://raw.githubusercontent.com/jaakkopasanen/AutoEq/master/results/";

int nearestBand(double freq) {
  if (!std::isfinite(freq) || freq <= 0.0) return -1;
  const double lf = std::log2(freq);
  int best = 0;
  for (int i = 1; i < 10; ++i)
    if (std::abs(lf - std::log2(kEqFreqs[i])) < std::abs(lf - std::log2(kEqFreqs[best]))) best = i;
  return best;
}

double interpLogFreq(const QList<QPair<double, double>> &pts, double f) {
  if (f <= pts.first().first) return pts.first().second;
  if (f >= pts.last().first) return pts.last().second;
  const double lt = std::log2(f);
  for (int i = 1; i < pts.size(); ++i) {
    if (pts[i].first >= f) {
      const double f0 = std::log2(pts[i - 1].first), span = std::log2(pts[i].first) - f0;
      return pts[i - 1].second + (span > 1e-6 ? (lt - f0) / span : 0.0) * (pts[i].second - pts[i - 1].second);
    }
  }
  return pts.last().second;
}

QString pctEncode(const QString &seg) {
  return QString::fromUtf8(QUrl::toPercentEncoding(QUrl::fromPercentEncoding(seg.toUtf8())));
}
bool safeRelativeAutoEqPath(const QString &path) {
  if (path.isEmpty() || path.size() > 512 || path.contains('\\') || path.contains('?') || path.contains('#'))
    return false;
  const auto parts = path.split('/', Qt::SkipEmptyParts);
  if (parts.size() < 2) return false;
  for (const auto &raw : parts) {
    const QString decoded = QUrl::fromPercentEncoding(raw.toUtf8());
    if (decoded.isEmpty() || decoded == "." || decoded == ".." || decoded.contains('/') || decoded.contains('\\'))
      return false;
    for (const QChar c : decoded)
      if (c.unicode() < 0x20 || c.unicode() == 0x7F) return false;
  }
  return true;
}
double roundTenth(double v) { return std::clamp(std::round(v * 10.0) / 10.0, -12.0, 12.0); }
}

AutoEq::AutoEq(const QString &cacheDir, QObject *parent)
    : QObject(parent), cacheFile(QDir::cleanPath(cacheDir + "/autoeq-index.md")) {}

void AutoEq::ensureCachedIndexLoaded() {
  if (diskChecked) return;
  diskChecked = true;
  QFileInfo fi(cacheFile);
  QFile f(cacheFile);
  if (fi.isFile() && fi.size() > 0 && f.open(QIODevice::ReadOnly)) {
    index = parseIndex(f.readAll());
    indexFetched = !index.isEmpty() && (QDateTime::currentMSecsSinceEpoch() - fi.lastModified().toMSecsSinceEpoch()) < 7LL * 86400000;
  }
}

void AutoEq::releaseMemory() {
  if (m_busy) return;
  index.clear();
  index.squeeze();
  m_results.clear();
  m_results.squeeze();
  indexFetched = false;
  diskChecked = false;
  if (net) {
    net->deleteLater();
    net = nullptr;
  }
}

QNetworkAccessManager *AutoEq::netManager() {
  if (!net) net = new QNetworkAccessManager(this);
  return net;
}

QNetworkReply *AutoEq::get(const QString &url) {
  QNetworkRequest req{QUrl(url)};
  req.setHeader(QNetworkRequest::UserAgentHeader, "SillyPlayer/" SILLYPLAYER_VERSION);
  req.setTransferTimeout(15000);
  return netManager()->get(req);
}

void AutoEq::finish(const QString &status) {
  m_busy = false;
  m_status = status;
  emit changed();
}

QList<AutoEq::IndexEntry> AutoEq::parseIndex(const QByteArray &markdown) {
  QList<IndexEntry> out;
  // grab the raw target before stripping leading dot-slash
  // the old optional-dot regex literally ate the first dot of parent traversal and let it sneak past
  static const QRegularExpression lineRe(R"(\[([^\]]+)\]\(([^)]+)\))");
  for (const auto &line : QString::fromUtf8(markdown).split('\n')) {
    const auto m = lineRe.match(line);
    if (!m.hasMatch()) continue;
    QString name = m.captured(1).trimmed(), path = m.captured(2).trimmed();
    if (name.isEmpty() || path.isEmpty() || path.startsWith("http")) continue;
    if (path.startsWith("./")) path.remove(0, 2);
    if (path.startsWith('/')) path.remove(0, 1);
    if (!safeRelativeAutoEqPath(path)) continue;
    const QString source = path.section('/', 0, 0);
    if (!source.isEmpty()) out << IndexEntry{name, source, path};
  }
  return out;
}

QVariantMap AutoEq::parseProfileText(const QString &text) {
  static const QRegularExpression preampRe(R"(Preamp:\s*([+-]?\d+(?:\.\d+)?)\s*dB)", QRegularExpression::CaseInsensitiveOption);
  static const QRegularExpression filterRe(R"(Filter\s+\d+:\s*ON\s+\w+\s+Fc\s+(\d+(?:\.\d+)?)\s*Hz\s+Gain\s+([+-]?\d+(?:\.\d+)?)\s*dB)", QRegularExpression::CaseInsensitiveOption);
  static const QRegularExpression graphicRe(R"(GraphicEQ:\s*(.+))", QRegularExpression::CaseInsensitiveOption);
  const auto pm = preampRe.match(text);
  double preamp = pm.hasMatch() ? std::clamp(pm.captured(1).toDouble(), -12.0, 12.0) : 0.0;
  double accum[10] = {};
  int hits[10] = {}, matched = 0;
  for (auto it = filterRe.globalMatch(text); it.hasNext();) {
    const auto m = it.next();
    const int idx = nearestBand(m.captured(1).toDouble());
    const double g = m.captured(2).toDouble();
    if (idx >= 0 && std::isfinite(g)) { accum[idx] += g; ++hits[idx]; ++matched; }
  }
  QVariantList gains;
  if (matched > 0) {
    for (int i = 0; i < 10; ++i) gains << roundTenth(hits[i] ? accum[i] / hits[i] : 0.0);
    return {{"ok", true}, {"preamp", roundTenth(preamp)}, {"gains", gains}};
  }
  if (const auto gm = graphicRe.match(text); gm.hasMatch()) {
    QList<QPair<double, double>> pts;
    for (const auto &pair : gm.captured(1).split(';', Qt::SkipEmptyParts)) {
      const auto p = pair.trimmed().split(QRegularExpression("\\s+"), Qt::SkipEmptyParts);
      if (p.size() >= 2 && p[0].toDouble() > 0.0 && std::isfinite(p[1].toDouble())) pts << qMakePair(p[0].toDouble(), p[1].toDouble());
    }
    if (!pts.isEmpty()) {
      std::sort(pts.begin(), pts.end(), [](const auto &a, const auto &b) { return a.first < b.first; });
      double peak = 0.0;
      for (double f : kEqFreqs) { const double v = roundTenth(interpLogFreq(pts, f)); peak = std::max(peak, v); gains << v; }
      if (std::abs(preamp) < 0.01 && peak > 0.0) preamp = -peak;
      return {{"ok", true}, {"preamp", roundTenth(preamp)}, {"gains", gains}};
    }
  }
  return {{"ok", false}, {"error", "Could not parse AutoEQ profile"}};
}

void AutoEq::runLocalSearch(const QString &query) {
  const QString q = query.trimmed().toLower();
  m_results.clear();
  if (q.isEmpty()) { m_status.clear(); emit changed(); return; }
  const auto tokens = q.split(QRegularExpression("\\s+"), Qt::SkipEmptyParts);
  QList<QPair<int, IndexEntry>> ranked;
  for (const auto &e : index) {
    const QString hay = (e.name + " " + e.source).toLower();
    if (!std::all_of(tokens.cbegin(), tokens.cend(), [&](const QString &t) { return hay.contains(t); })) continue;
    const QString ln = e.name.toLower();
    int score = (ln == q ? 100 : ln.startsWith(q) ? 60 : ln.contains(q) ? 30 : 0) +
                (e.source.compare("oratory1990", Qt::CaseInsensitive) == 0 ? 15 : e.source.compare("crinacle", Qt::CaseInsensitive) == 0 ? 10 : 0);
    ranked << qMakePair(score, e);
  }
  std::stable_sort(ranked.begin(), ranked.end(), [](const auto &a, const auto &b) {
    return a.first != b.first ? a.first > b.first : a.second.name.compare(b.second.name, Qt::CaseInsensitive) < 0;
  });
  for (int i = 0; i < std::min<int>(30, ranked.size()); ++i)
    m_results << QVariantMap{{"name", ranked[i].second.name}, {"source", ranked[i].second.source}, {"path", ranked[i].second.path}};
  m_status = m_results.isEmpty() ? "No matching headphone profiles found" : "";
  emit changed();
}

void AutoEq::search(const QString &query) {
  const QString q = query.trimmed();
  if (q.isEmpty()) { m_results.clear(); m_status.clear(); emit changed(); return; }
  ensureCachedIndexLoaded();
  if (!index.isEmpty() && indexFetched) { runLocalSearch(q); return; }
  if (m_busy) return;
  m_busy = true;
  m_status = "Loading AutoEQ headphone index…";
  emit changed();
  auto *reply = get(QString(kAutoEqBase) + "INDEX.md");
  connect(reply, &QNetworkReply::finished, this, [this, reply, q] {
    reply->deleteLater();
    m_busy = false;
    if (reply->error() != QNetworkReply::NoError) {
      if (!index.isEmpty()) runLocalSearch(q);
      else finish("Could not load AutoEQ index: " + reply->errorString());
      return;
    }
    const QByteArray payload = reply->read(4 * 1024 * 1024 + 1);
    if (payload.size() > 4 * 1024 * 1024) { finish("AutoEQ index exceeded size limit"); return; }
    const auto parsed = parseIndex(payload);
    if (parsed.isEmpty()) { finish("AutoEQ index returned no entries"); return; }
    index = parsed;
    indexFetched = true;
    QDir().mkpath(QFileInfo(cacheFile).absolutePath());
    if (QFile out(cacheFile); out.open(QIODevice::WriteOnly | QIODevice::Truncate)) out.write(payload);
    runLocalSearch(q);
  });
}

void AutoEq::fetchProfile(const QString &path, const QString &name) {
  if (m_busy || path.trimmed().isEmpty()) return;
  if (!safeRelativeAutoEqPath(path.trimmed())) {
    finish("Invalid AutoEQ profile path");
    return;
  }
  m_busy = true;
  m_status = "Fetching " + name + "…";
  emit changed();
  QStringList segs;
  for (const auto &seg : path.trimmed().split('/', Qt::SkipEmptyParts)) segs << pctEncode(seg);
  const QString leaf = QUrl::fromPercentEncoding(path.trimmed().section('/', -1).toUtf8());
  const QString base = QString(kAutoEqBase) + segs.join('/') + "/";
  fetchProfileUrl(base + pctEncode(leaf + " FixedBandEQ.txt"), name, base + pctEncode(leaf + " GraphicEQ.txt"));
}

void AutoEq::fetchProfileUrl(const QString &url, const QString &name, const QString &fallbackUrl) {
  if (!url.startsWith(QLatin1String(kAutoEqBase))) {
    finish("Blocked unexpected AutoEQ URL");
    return;
  }
  auto *reply = get(url);
  connect(reply, &QNetworkReply::finished, this, [this, reply, name, fallbackUrl] {
    reply->deleteLater();
    const QByteArray raw = reply->error() == QNetworkReply::NoError ? reply->read(128 * 1024 + 1) : QByteArray();
    const bool tooBig = raw.size() > 128 * 1024;
    const auto parsed = (reply->error() == QNetworkReply::NoError && !tooBig)
                            ? parseProfileText(QString::fromUtf8(raw))
                            : QVariantMap{{"ok", false}, {"error", tooBig ? "AutoEQ profile too large" : ("Could not download AutoEQ profile: " + reply->errorString())}};
    if (!parsed["ok"].toBool()) {
      if (!fallbackUrl.isEmpty()) { fetchProfileUrl(fallbackUrl, name, {}); return; }
      finish(parsed["error"].toString());
      return;
    }
    finish("Loaded AutoEQ: " + name);
    emit profileReady(name, parsed["gains"].toList(), parsed["preamp"].toDouble());
  });
}
