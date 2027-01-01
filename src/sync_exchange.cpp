#include "sync.h"
#include "sync_internal.h"
#include "platformfiles.h"
#include <QDateTime>
#include <QDir>
#include <QElapsedTimer>
#include <QFile>
#include <QFileInfo>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QSaveFile>
#include <QSqlError>
#include <QSqlQuery>
#include <QSslSocket>
#include <QTimer>
#include <QUrl>
#include <QtConcurrent>
#include <algorithm>
#include <cmath>
#include <stdexcept>

using namespace SyncInternal;
qint64 SyncManager::commitEntity(const QString &entity, const QString &key,
                                 const QVariant &payload,
                                 const QString &author, bool force) {
  auto previous = s->rows("SELECT revision,payload FROM sync_entities WHERE "
                          "entity=? AND key=?",
                          {entity, key})
                      .value(0)
                      .toMap();
  const auto encoded = json(payload);
  if (!force && previous["payload"].toByteArray() == encoded)
    return previous["revision"].toLongLong();
  if (!s->exec(
          "INSERT INTO sync_changes(entity,key,payload,author) VALUES(?,?,?,?)",
          {entity, key, QString::fromUtf8(encoded), author}))
    throw std::runtime_error(s->error().toStdString());
  const auto revision = s->rows("SELECT last_insert_rowid() AS id")
                            .first()
                            .toMap()["id"]
                            .toLongLong();
  if (!s->exec("INSERT INTO sync_entities VALUES(?,?,?,?,?) ON "
               "CONFLICT(entity,key) DO UPDATE SET "
               "revision=excluded.revision,payload=excluded.payload,author="
               "excluded.author",
               {entity, key, revision, QString::fromUtf8(encoded), author}))
    throw std::runtime_error(s->error().toStdString());
  // pending choices stay aligned with the latest desktop snapshot
  // callers pass the displayed revision when resolving, so stale clicks cannot overwrite it
  s->exec("UPDATE sync_conflicts SET local=?,revision=? WHERE entity=? AND key=?",
          {QString::fromUtf8(encoded), revision, entity, key});
  return revision;
}
QVariantMap SyncManager::changes(qint64 cursor, int limit) const {
  // stream the journal instead of first retaining hundreds of potentially large playlist-order payloads
  // the cursor advances only for rows in this page
  QSqlQuery query(s->db());
  query.setForwardOnly(true);
  query.prepare("SELECT revision,entity,key,payload FROM sync_changes WHERE revision>? ORDER BY revision LIMIT ?");
  query.addBindValue(cursor);
  query.addBindValue(qBound(1, limit, 500) + 1);
  if (!query.exec()) return {{"error", "Cannot read sync journal"}};
  QVariantList rows;
  qint64 last = cursor, bytes = 0;
  bool more = false;
  while (query.next()) {
    const auto payload = query.value(3).toByteArray();
    const qint64 rowBytes = payload.size() + query.value(1).toString().size() + query.value(2).toString().size() + 128;
    if (rows.size() >= qBound(1, limit, 500) || (!rows.isEmpty() && bytes + rowBytes > 1024 * 1024)) {
      more = true;
      break;
    }
    last = query.value(0).toLongLong();
    rows << QVariantMap{{"revision", last}, {"entity", query.value(1)},
                        {"key", query.value(2)}, {"payload", decode(payload)}};
    bytes += rowBytes;
  }
  const qint64 latest = s->rows("SELECT COALESCE(MAX(revision),0) AS r FROM sync_changes").value(0).toMap()["r"].toLongLong();
  return {{"changes", rows}, {"cursor", last}, {"latest", latest}, {"more", more},
          {"deviceId", s->setting("libraryIdentity")}};
}

QString SyncManager::canonicalKey(const QString &peer, const QString &entity,
                                  const QString &key) const {
  return s
      ->rows("SELECT canonical FROM sync_aliases WHERE peer=? AND entity=? AND "
             "remote=?",
             {peer, entity, key})
      .value(0)
      .toMap()
      .value("canonical", key)
      .toString();
}
QVariantMap SyncManager::rewrite(const QString &peer, const QString &entity,
                                 QVariantMap payload) const {
  if (entity == "members") {
    payload.remove("position");
    payload["collection"] =
        canonicalKey(peer, "collections", payload["collection"].toString());
    payload["track"] =
        canonicalKey(peer, "tracks", payload["track"].toString());
  }
  if (entity == "orders") {
    payload["id"] = canonicalKey(peer, "collections", payload["id"].toString());
    QVariantList entries;
    for (const auto &v : payload["entries"].toList())
      entries << canonicalKey(peer, "members", v.toString());
    payload["entries"] = entries;
  }
  if (entity == "counters" && !payload.contains("component"))
    payload["component"] = payload["track"];
  if (entity == "likes" || entity == "lyrics" || entity == "plays" || entity == "counters")
    payload["track"] =
        canonicalKey(peer, "tracks", payload["track"].toString());
  return payload;
}
bool SyncManager::apply(const QString &entity, const QString &key,
                        const QVariant &value, QString *why) {
  auto reject = [&](const QString &message) {
    *why = message;
    return false;
  };
  const auto p = value.toMap();
  const bool remove = !value.isValid() || value.isNull();
  if (entity == "tracks") {
    if (remove) {
      s->exec("DELETE FROM sync_media_pending WHERE track=?", {key});
      return s->exec(
          "UPDATE tracks SET deleted=1,available=0,mergedInto='sync-deleted' "
          "WHERE id=?",
          {key});
    }
    bool speedOk = false, volumeOk = false;
    const double speed = p.value("speed", 1).toDouble(&speedOk),
                 volume = p.value("volumePercent", 100).toDouble(&volumeOk);
    if (!speedOk || !volumeOk || !std::isfinite(speed) || speed < .5 ||
        speed > 2 || !std::isfinite(volume) || volume < 0 || volume > 300)
      return reject("Invalid playback modifiers");
    for (const auto &field : {"audioHash", "artHash"})
      if (!p.value(field).toString().isEmpty() &&
          !validHash(p[field].toString()))
        return reject("Invalid content hash");
    auto old =
        s->rows("SELECT * FROM tracks WHERE id=?", {key}).value(0).toMap();
    const qint64 addedVal = p.value("added").toLongLong() > 0
                                ? p.value("added").toLongLong()
                                : QDateTime::currentMSecsSinceEpoch();
    if (old.isEmpty() &&
        !s->exec("INSERT INTO tracks(id,path,added,available,managed) "
                 "VALUES(?,?,?,0,1)",
                 {key, "sync://" + key, addedVal}))
      return reject(s->error());
    QStringList sets;
    QVariantList args;
    const auto hash = p.value("audioHash").toString();
    const auto blob =
        s->rows("SELECT * FROM sync_blobs WHERE hash=? AND kind='audio'",
                {hash})
            .value(0)
            .toMap();
    QFileInfo blobFile(blob["path"].toString());
    const bool ready = blobFile.isFile() &&
                       blobFile.size() == blob["size"].toLongLong() &&
                       blobFile.lastModified().toMSecsSinceEpoch() ==
                           blob["mtime"].toLongLong();
    const auto oldWire = s->rows("SELECT payload FROM sync_entities WHERE "
                                 "entity='tracks' AND key=?",
                                 {key})
                             .value(0)
                             .toMap();
    const auto oldHash = decode(oldWire["payload"].toByteArray())
                             .toMap()["audioHash"]
                             .toString();
    const auto waiting =
        s->rows("SELECT actual FROM sync_media_pending WHERE track=?", {key})
            .value(0)
            .toMap();
    const auto actual = waiting.value("actual", oldHash).toString();
    if (QFileInfo(old["path"].toString()).isFile() && hash != actual && !ready)
      s->exec("INSERT INTO sync_media_pending VALUES(?,?,?) ON CONFLICT(track) "
              "DO UPDATE SET desired=excluded.desired",
              {key, hash, actual});
    else
      s->exec("DELETE FROM sync_media_pending WHERE track=?", {key});
    for (const auto &field :
         {"title", "artist", "album", "albumArtist", "genre", "sourceUrl",
          "uploader", "videoTitle", "videoId", "sourceProvider", "sourceItemId"}) {
      // keep existing desktop videoId when older android clients omit it from wire payloads
      if (QString(field) == "videoId" && !old.isEmpty() && !p.contains("videoId"))
        continue;
      const auto text = p.value(field, QString("")).toString();
      if (text.size() > 16384)
        return reject("Metadata field is too long");
      sets << QString(field) + "=?";
      args << text;
    }
    for (const auto &field : {"year", "number", "disc", "duration"}) {
      // keep existing desktop disc number when older android clients omit it from wire payloads
      if (QString(field) == "disc" && !old.isEmpty() && !p.contains("disc"))
        continue;
      sets << QString(field) + "=?";
      args << p.value(field, 0);
    }
    sets << "speed=?" << "nightcore=?" << "volumePercent=?" << "deleted=0"
         << "mergedInto=''";
    args << speed << p.value("nightcore", false).toBool() << volume;
    if (ready && (old["path"].toString().startsWith("sync://") ||
                  old.isEmpty() || hash != actual ||
                  old["path"].toString() == blob["path"].toString())) {
      sets << "path=?" << "available=1";
      args << blob["path"];
    }
    if (validHash(p["artHash"].toString())) {
      const auto art =
          s->rows("SELECT path FROM sync_blobs WHERE hash=?", {p["artHash"]})
              .value(0)
              .toMap()["path"]
              .toString();
      if (QFileInfo::exists(art)) {
        sets << "art=?";
        args << QUrl::fromLocalFile(art).toString();
      }
    }
    args << key;
    if (!s->exec("UPDATE tracks SET " + sets.join(',') + " WHERE id=?", args)) return reject(s->error());
    return true;
  }
  if (entity == "collections") {
    if (remove)
      return s->exec("DELETE FROM collections WHERE id=?", {key});
    if (!QStringList{"playlist", "custom"}.contains(p["kind"].toString()) ||
        p["name"].toString().trimmed().isEmpty())
      return reject("Invalid collection");
    auto cover =
        s->rows("SELECT path FROM sync_blobs WHERE hash=?", {p["artHash"]})
            .value(0)
            .toMap()["path"]
            .toString();
    if (!cover.isEmpty())
      cover = QUrl::fromLocalFile(cover).toString();
    return s->exec(
        "INSERT INTO collections VALUES(?,?,?,?) ON CONFLICT(id) DO UPDATE SET "
        "name=excluded.name,kind=excluded.kind,art=CASE WHEN excluded.art<>'' "
        "THEN excluded.art ELSE collections.art END",
        {key, p["name"], p["kind"], cover.isNull() ? QString("") : cover});
  }
  if (entity == "orders") {
    if (remove)
      return true;
    if (s->rows("SELECT id FROM collections WHERE id=?", {key}).isEmpty())
      return reject("Missing collection for order");
    auto requested = p["entries"].toList();
    if (requested.size() > 100000)
      return reject("Collection order is too large");
    const auto existing = s->rows("SELECT id,position FROM members WHERE collection=? ORDER BY position,id", {key});
    QHash<QString, int> positions;
    for (const auto &value : existing) {
      const auto row = value.toMap();
      positions.insert(row["id"].toString(), row["position"].toInt());
    }
    QSet<QString> seen;
    QStringList order;
    order.reserve(requested.size());
    for (const auto &v : requested) {
      const auto id = v.toString();
      if (id.isEmpty() || seen.contains(id))
        return reject("Invalid or duplicate collection occurrence");
      seen.insert(id);
      if (positions.contains(id)) order << id;
      else if (!s->rows("SELECT id FROM members WHERE id=?", {id}).isEmpty())
        return reject("Occurrence belongs to another collection");
    }
    for (const auto &value : existing) {
      const auto id = value.toMap()["id"].toString();
      if (!seen.contains(id)) order << id;
    }
    QSqlQuery update(s->db());
    if (!update.prepare("UPDATE members SET position=? WHERE id=?"))
      return reject(update.lastError().text());
    for (int i = 0; i < order.size(); ++i) {
      if (positions.value(order[i], -1) == i) continue;
      update.bindValue(0, i);
      update.bindValue(1, order[i]);
      if (!update.exec()) return reject(update.lastError().text());
    }
    return true;
  }
  if (entity == "members") {
    if (remove)
      return s->exec("DELETE FROM members WHERE id=?", {key});
    if (s->rows("SELECT id FROM tracks WHERE id=?", {p["track"]}).isEmpty() ||
        s->rows("SELECT id FROM collections WHERE id=?", {p["collection"]})
            .isEmpty())
      return reject("Missing collection or track dependency");
    return s->exec(
        "INSERT INTO members VALUES(?,?,?,(SELECT COALESCE(MAX(position),-1)+1 "
        "FROM members WHERE collection=?)) ON CONFLICT(id) DO UPDATE SET "
        "collection=excluded.collection,track=excluded.track",
        {key, p["collection"], p["track"], p["collection"]});
  }
  if (entity == "likes") {
    if (remove)
      return s->exec("DELETE FROM likes WHERE track=?", {key});
    return s->exec("INSERT OR IGNORE INTO likes VALUES(?)",
                   {p.value("track", key)});
  }
  if (entity == "lyrics") {
    if (remove)
      return s->exec("DELETE FROM track_lyrics WHERE track=?", {key});
    const QString tid = p.value("track", key).toString();
    if (s->rows("SELECT id FROM tracks WHERE id=?", {tid}).isEmpty())
      return reject("Missing song for lyrics");
    const QString text = p.value("lyrics").toString();
    if (text.size() > 512 * 1024) return reject("Lyrics text exceeds size limit");
    const int offsetMs = std::clamp(p.value("offsetMs").toInt(), -30000, 30000);
    const int isSynced = p.value("isSynced").toBool() ? 1 : 0;
    const int picked = p.value("picked").toBool() ? 1 : 0;
    const int suppressed = p.value("suppressed").toBool() ? 1 : 0;
    const qint64 fetchedAt = p.value("fetchedAt").toLongLong();
    const qint64 updatedAt = p.value("updatedAt").toLongLong();
    const QString source = p.value("source").toString().left(64);
    // manual picks win over auto-fetched lyrics, otherwise newer updatedAt wins
    const auto existing = s->rows("SELECT picked,updatedAt FROM track_lyrics WHERE track=?", {tid}).value(0).toMap();
    if (!existing.isEmpty()) {
      const int curPicked = existing.value("picked").toBool() ? 1 : 0;
      const qint64 curUpdated = existing.value("updatedAt").toLongLong();
      if (curPicked > picked) return true;
      if (curPicked == picked && curUpdated > updatedAt) return true;
    }
    return s->exec(
        "INSERT INTO track_lyrics(track,lyrics,isSynced,source,offsetMs,picked,suppressed,fetchedAt,updatedAt) "
        "VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT(track) DO UPDATE SET "
        "lyrics=excluded.lyrics,isSynced=excluded.isSynced,source=excluded.source,"
        "offsetMs=excluded.offsetMs,picked=excluded.picked,suppressed=excluded.suppressed,"
        "fetchedAt=excluded.fetchedAt,updatedAt=excluded.updatedAt",
        {tid, text, isSynced, source, offsetMs, picked, suppressed, fetchedAt, updatedAt});
  }
  if (entity == "counters") {
    if (remove)
      return true;
    const auto ms = p["milliseconds"].toLongLong(),
               plays = p["plays"].toLongLong();
    if (ms < 0 || plays < 0 || p["device"].toString().isEmpty())
      return reject("Invalid listening counters");
    return s->exec(
        "INSERT INTO sync_counters VALUES(?,?,?,?,?,?) ON "
        "CONFLICT(device,component) DO UPDATE SET "
        "track=excluded.track,milliseconds=MAX(milliseconds,excluded."
        "milliseconds),plays=MAX(plays,excluded.plays),lastPlayed=MAX("
        "lastPlayed,excluded.lastPlayed)",
        {p["device"], p.value("component", p.value("track", QString(""))),
         p.value("track", QString("")), ms, plays, p.value("lastPlayed", 0)});
  }
  if (entity == "plays") {
    if (remove)
      return true;
    if (s->rows("SELECT id FROM tracks WHERE id=?", {p["track"]}).isEmpty())
      return reject("Missing song for listening event");
    return s->exec("INSERT OR IGNORE INTO listening_plays VALUES(?,?,?)",
                   {key, p["track"], p["playedAt"]});
  }
  return reject("Unknown sync entity");
}
QVariantMap SyncManager::beginExchange(bool scoped, const QVariantList &operations) {
  if (maintenance())
    return {{"error", "Library maintenance is in progress"}, {"retry", true}};
  if (preparing || scopedPreparing)
    return {{"error", "Preparing desktop library"}, {"retry", true}};
  if (!scoped && hasNonCounterDirty()) {
    prepare();
    return {{"error", "Preparing desktop library"}, {"retry", true}};
  }
  emit aboutToApply();
  // listening::flush may have created new local dirt, capture it before any remote merge
  for (auto value : s->rows(
           "SELECT * FROM sync_dirty WHERE entity IN ('counters','plays')")) {
    auto row = value.toMap();
    auto payload = wire(row["entity"].toString(), row["key"].toString());
    commitEntity(row["entity"].toString(), row["key"].toString(),
                 payload.isEmpty() ? QVariant() : QVariant(payload),
                 s->setting("libraryIdentity").toString());
    s->exec("DELETE FROM sync_dirty WHERE entity=? AND key=? AND generation=?",
            {row["entity"], row["key"], row["generation"]});
  }
  if (!scoped && hasNonCounterDirty()) {
    prepare();
    return {{"error", "Preparing latest library changes"}, {"retry", true}};
  }
  if (scoped && hasDirtyForOperations(operations)) {
    // prepare only the specific overlapping dirty items for this scoped push
    QVariantList scopedDirty;
    QSet<QString> seen;
    for (const auto &v : operations) {
      const auto op = v.toMap();
      const QString entity = op["entity"].toString(), key = op["key"].toString();
      if (entity == "counters" || entity == "plays" || key.isEmpty()) continue;
      const QString id = entity + ":" + key;
      if (seen.contains(id)) continue;
      seen.insert(id);
      const auto row = s->rows("SELECT * FROM sync_dirty WHERE entity=? AND key=? LIMIT 1", {entity, key}).value(0).toMap();
      if (!row.isEmpty()) scopedDirty << row;
    }
    if (!scopedDirty.isEmpty()) {
      const QVariantList items = buildPrepareItems(scopedDirty);
      QSet<QString> paths;
      for (const auto &value : items) {
        const auto item = value.toMap();
        if (!item["path"].toString().isEmpty()) paths.insert(item["path"].toString());
        const auto art = filePath(item["art"].toString());
        if (!art.isEmpty()) paths.insert(art);
      }
      QVariantMap byPath;
      for (const auto &path : paths) {
        const auto row = s->rows("SELECT * FROM sync_blobs WHERE path=? ORDER BY mtime DESC LIMIT 1", {path}).value(0);
        if (row.isValid()) byPath[path] = row;
      }
      QString err;
      const auto prepared = hashPrepareBatch(items, byPath, prepareStop);
      if (!prepared.contains("error") && !prepared.value("cancelled").toBool())
        commitPreparedResult(prepared, &err);
    }
  }
  return {};
}
QVariantMap SyncManager::exchange(const QString &peer, const QVariantList &operations, bool scoped) {
  if (operations.size() > 500) return {{"error", "Too many operations"}};
  if (exchanging || resolving) return {{"error", "Another sync request is in progress"}, {"retry", true}};
  const auto ready = beginExchange(scoped, operations);
  if (!ready.isEmpty()) return ready;
  const auto response = applyOperations(peer, operations);
  finishExchange();
  flushApplied();
  return response;
}
QVariantMap SyncManager::applyOperations(const QString &peer, const QVariantList &operations) {
  QVariantList results, aliases;
  for (auto value : operations) {
    auto op = value.toMap();
    const QString opId = op["opId"].toString(),
                  entity = op["entity"].toString(),
                  remote = op["key"].toString();
    if (opId.isEmpty() || opId.size() > 200 || remote.isEmpty() ||
        remote.size() > 200 ||
        !QStringList{"tracks", "collections", "members", "orders", "likes",
                     "lyrics", "counters", "plays"}
             .contains(entity)) {
      results << QVariantMap{
          {"opId", opId}, {"status", "error"}, {"error", "Invalid operation"}};
      continue;
    }
    const auto previous = s->rows("SELECT response FROM sync_operations WHERE "
                                  "peer=? AND operation=?",
                                  {peer, opId})
                              .value(0)
                              .toMap();
    if (!previous.isEmpty()) {
      results << decode(previous["response"].toByteArray());
      continue;
    }
    if (!s->db().transaction())
      return {{"error", "Cannot start sync transaction"}};
    s->exec("UPDATE sync_control SET applying=1 WHERE id=1");
    try {
      QString key = canonicalKey(
          peer, entity == "orders" ? QString("collections") : entity, remote);
      QVariant payload = op["payload"];
      if (payload.isValid() && !payload.isNull())
        payload = rewrite(peer, entity, payload.toMap());
      auto incoming = payload.toMap();
      auto current =
          s->rows("SELECT * FROM sync_entities WHERE entity=? AND key=?",
                  {entity, key})
              .value(0)
              .toMap();
      // independently imported identical audio shares an identity, distinct colliding UUIDs are remapped
      if (op["base"].toLongLong() == 0 && entity == "tracks" &&
          !incoming.isEmpty()) {
        const auto hash = incoming["audioHash"].toString();
        auto same =
            validHash(hash)
                ? s->rows("SELECT key FROM sync_entities WHERE entity='tracks' "
                          "AND json_extract(payload,'$.audioHash')=? AND "
                          "payload<>'null' LIMIT 1",
                          {hash})
                      .value(0)
                      .toMap()
                : QVariantMap{};
        if (!same.isEmpty())
          key = same["key"].toString();
        else if (!current.isEmpty() && decode(current["payload"].toByteArray())
                                               .toMap()
                                               .value("audioHash")
                                               .toString() != hash)
          key = uuid();
      } else if (op["base"].toLongLong() == 0 && entity == "collections" &&
                 !current.isEmpty() && !incoming.isEmpty() &&
                 decode(current["payload"].toByteArray()).toMap() != incoming)
        key = uuid();
      if (op["base"].toLongLong() == 0 && entity == "members" &&
          !current.isEmpty() && !incoming.isEmpty() &&
          decode(current["payload"].toByteArray()).toMap() != incoming)
        key = uuid();
      QVariantMap pendingAlias;
      if (key != remote) {
        s->exec("INSERT INTO sync_aliases VALUES(?,?,?,?) ON "
                "CONFLICT(peer,entity,remote) DO UPDATE SET "
                "canonical=excluded.canonical",
                {peer, entity, remote, key});
        pendingAlias = QVariantMap{
            {"entity", entity}, {"remote", remote}, {"canonical", key}};
        if (!incoming.isEmpty() &&
            (entity == "tracks" || entity == "collections" ||
             entity == "members")) {
          incoming["id"] = key;
          payload = incoming;
        }
        current =
            s->rows("SELECT * FROM sync_entities WHERE entity=? AND key=?",
                    {entity, key})
                .value(0)
                .toMap();
      }
      if (entity == "likes" || entity == "lyrics") {
        key = canonicalKey(peer, "tracks", remote);
        if (!incoming.isEmpty()) {
          incoming["track"] = key;
          payload = incoming;
        }
      }
      if (entity == "counters") {
        if (incoming.isEmpty())
          throw std::runtime_error("Cannot delete listening counters");
        if (incoming["device"].toString() != peer)
          throw std::runtime_error("Cannot publish another device's counters");
        key = incoming["device"].toString() + ":" +
              incoming.value("component", incoming["track"]).toString();
      }
      if (entity == "plays") {
        if (incoming.isEmpty())
          throw std::runtime_error("Cannot delete listening play history");
        const QString sessionKey = incoming.value("session", key).toString().trimmed();
        if (sessionKey.isEmpty() || sessionKey.size() > 200)
          throw std::runtime_error("Invalid listening play session key");
        key = sessionKey;
      }
      current = s->rows("SELECT * FROM sync_entities WHERE entity=? AND key=?",
                        {entity, key})
                    .value(0)
                    .toMap();
      if (entity == "plays" && !current.isEmpty() && !current["author"].toString().isEmpty() &&
          current["author"].toString() != peer) {
        throw std::runtime_error("Cannot overwrite another device's listening play");
      }
      const auto revision = current["revision"].toLongLong(),
                 base = op["base"].toLongLong();
      auto currentPayload = decode(current["payload"].toByteArray());
      auto baseline = decode(s->rows("SELECT payload FROM sync_changes WHERE "
                                     "revision=? AND entity=? AND key=?",
                                     {base, entity, key})
                                 .value(0)
                                 .toMap()["payload"]
                                 .toByteArray());
      QStringList conflicts;
      bool mergedOrder = false;
      if (entity == "orders" && !incoming.isEmpty() && revision != base &&
          current["author"].toString() != peer && !baseline.toMap().isEmpty()) {
        const auto old = baseline.toMap()["entries"].toList(),
                   now = currentPayload.toMap()["entries"].toList(),
                   sent = incoming["entries"].toList();
        auto keys = [](const QVariantList &values) {
          QSet<QString> result;
          for (const auto &value : values) result.insert(value.toString());
          return result;
        };
        const auto common = keys(old).intersect(keys(now)).intersect(keys(sent));
        auto shared = [&](const QVariantList &values) {
          QVariantList result;
          for (const auto &v : values)
            if (common.contains(v.toString())) result << v;
          return result;
        };
        const auto before = shared(old), desktop = shared(now),
                   phoneOrder = shared(sent);
        const bool movedHere = desktop != before,
                   movedThere = phoneOrder != before;
        if (!(movedHere && movedThere && desktop != phoneOrder)) {
          auto p = incoming;
          QVariantList merged = movedThere ? sent : now;
          auto present = keys(merged);
          for (const auto &v : (movedThere ? now : sent))
            if (!present.contains(v.toString())) {
              merged << v;
              present.insert(v.toString());
            }
          p["entries"] = merged;
          payload = p;
          mergedOrder = true;
        }
      }
      if (!mergedOrder && entity != "counters" && entity != "plays" && entity != "lyrics" &&
          json(payload) != json(currentPayload)) {
        if (payload.isNull() || !payload.isValid()) {
          if (currentPayload.isValid() && !currentPayload.isNull() &&
              (entity == "tracks" || revision != base))
            conflicts << "deletion";
        } else if (revision != base && current["author"].toString() != peer) {
          if (currentPayload.isNull() || !currentPayload.isValid()) {
            // preserve null local deletion and full phone payload instead of merging into an empty map
            conflicts << "deletion";
            currentPayload = QVariant();
            payload = incoming;
          } else {
            auto old = baseline.toMap(), now = currentPayload.toMap(),
                 merged = now, desktopChoice = now;
            for (auto it = incoming.cbegin(); it != incoming.cend(); ++it) {
              if (syncValuesEqual(it.value(), old.value(it.key())))
                continue;
              if (!syncValuesEqual(now.value(it.key()), old.value(it.key())) &&
                  !syncValuesEqual(now.value(it.key()), it.value()))
                conflicts << it.key();
              else
                desktopChoice[it.key()] = it.value();
              merged[it.key()] = it.value();
            }
            payload = merged;
            if (!conflicts.isEmpty())
              currentPayload = desktopChoice;
          }
        }
      }
      QVariantMap response{{"opId", opId}, {"entity", entity}, {"key", key}};
      if (!conflicts.isEmpty()) {
        const auto id = uuid();
        s->exec("INSERT INTO sync_conflicts VALUES(?,?,?,?,?,?,?,?,?)",
                {id, peer, opId, entity, key,
                 QString::fromUtf8(json(currentPayload)),
                 QString::fromUtf8(json(payload)), revision,
                 QString::fromUtf8(json(conflicts))});
        response.insert("status", "conflict");
        response.insert("conflict", id);
        response.insert("local", currentPayload);
        response.insert("remote", payload);
        response.insert("revision", revision);
        response.insert("fields", conflicts);
      } else {
        QString why;
        if (!apply(entity, key, payload, &why))
          throw std::runtime_error(why.toStdString());
        if (entity == "counters" || entity == "orders" || entity == "lyrics")
          payload = wire(entity, key);
        if (entity == "plays" && !payload.toMap().isEmpty()) {
          auto p = payload.toMap();
          p["qualified"] = true;
          payload = p;
        }
        const auto next = commitEntity(entity, key, payload, peer);
        response.insert("status", "applied");
        response.insert("revision", next);
        response.insert("payload", payload);
      }
      s->exec("INSERT INTO sync_operations VALUES(?,?,?)",
              {peer, opId, QString::fromUtf8(json(response))});
      s->exec("UPDATE sync_control SET applying=0 WHERE id=1");
      if (!s->db().commit())
        throw std::runtime_error("Could not commit sync operation");
      // emit aliases only after the op commits so rolled-back ops never remap the phone
      if (!pendingAlias.isEmpty())
        aliases << pendingAlias;
      results << response;
    } catch (const std::exception &e) {
      s->db().rollback();
      results << QVariantMap{{"opId", opId},
                             {"status", "error"},
                             {"error", QString::fromUtf8(e.what())}};
    }
  }
  return {{"results", results}, {"aliases", aliases}};
}
void SyncManager::finishExchange() {
  // counter maxima are authoritative, replaying an operation cannot increment them twice
  s->db().transaction();
  s->exec("UPDATE sync_control SET applying=1 WHERE id=1");
  s->exec("INSERT INTO track_listens(track,plays,lastPlayed) SELECT "
          "track,SUM(plays),MAX(lastPlayed) FROM sync_counters WHERE track<>'' "
          "AND track IN (SELECT id FROM tracks) GROUP BY track HAVING 1 ON "
          "CONFLICT(track) DO UPDATE SET "
          "plays=excluded.plays,lastPlayed=excluded.lastPlayed");
  s->exec("UPDATE listening_totals SET milliseconds=(SELECT "
          "COALESCE(SUM(milliseconds),0) FROM sync_counters) WHERE id=1");
  s->exec("UPDATE sync_control SET applying=0 WHERE id=1");
  s->db().commit();
  scheduleApplied();
  emitStatus(false);
}
// each operation commits before yielding, so painting, cancellation and local actions keep working without exposing a half-written SQLite transaction
void SyncManager::exchangeAsync(QSslSocket *socket, const QString &peer,
                                const QVariantList &operations, bool scoped) {
  if (operations.size() > 500) {
    reply(socket, 400, {{"error", "Too many operations"}}); return;
  }
  if (exchanging || resolving) {
    reply(socket, 503, {{"error", "Another sync request is in progress"}, {"retry", true}}); return;
  }
  const auto ready = beginExchange(scoped, operations);
  if (!ready.isEmpty()) { reply(socket, ready.value("retry").toBool() ? 503 : 500, ready); return; }
  noteTransferActivity("Syncing library changes…", false);
  struct Batch { QVariantList operations, results, aliases; qsizetype next = 0; bool anyConflicts = false; };
  auto batch = std::make_shared<Batch>();
  batch->operations = operations;
  auto timer = new QTimer(this);
  timer->setSingleShot(true);
  QPointer<QSslSocket> connection(socket);
  exchanging = true;
  emitStatus(false);
  connect(timer, &QTimer::timeout, this, [this, timer, batch, connection, peer, scoped] {
    auto complete = [&](int code, const QVariantMap &response) {
      exchanging = false;
      timer->deleteLater();
      finishExchange();
      if (batch->anyConflicts) emit conflictsChanged();
      if (connection) reply(connection, code, response);
      if (!scoped && hasNonCounterDirty())
        QTimer::singleShot(15, this, &SyncManager::prepare);
    };
    if (closing || !connection || connection->state() == QAbstractSocket::UnconnectedState) {
      complete(503, {{"error", "Sync connection closed"}, {"retry", true}}); return;
    }
    if (maintenance()) {
      complete(503, {{"error", "Library maintenance is in progress"}, {"retry", true}}); return;
    }
    // ignore listening counter/play flushes mid-batch so active playback never aborts sync
    if (!scoped && hasNonCounterDirty()) {
      complete(503, {{"error", "Desktop library changed during sync"}, {"retry", true}}); return;
    }
    QElapsedTimer slice; slice.start();
    int processed = 0;
    while (batch->next < batch->operations.size()) {
      const auto response = applyOperations(peer, {batch->operations[batch->next++]});
      if (response.contains("error")) { complete(500, response); return; }
      const auto resList = response.value("results").toList();
      for (const auto &rv : resList)
        if (rv.toMap().value("status").toString() == "conflict") batch->anyConflicts = true;
      batch->results += resList;
      batch->aliases += response.value("aliases").toList();
      if (++processed >= 8 || slice.elapsed() >= 5) break;
    }
    if (batch->next == batch->operations.size())
      complete(200, {{"results", batch->results}, {"aliases", batch->aliases}});
    else timer->start(0);
  });
  timer->start(0);
}
QVariantMap SyncManager::resolveConflict(const QString &id, bool usePhone,
    qint64 expectedRevision, const QString &expectedPhone, const QString &peer, bool tracksOnly) {
  auto outcome = [&](const QString &status, const QString &text = QString()) {
    return QVariantMap{{"id", id}, {"status", status}, {"message", text}};
  };
  const auto c = s->rows("SELECT * FROM sync_conflicts WHERE id=?", {id}).value(0).toMap();
  if (c.isEmpty()) return outcome("missing", "Choice was already resolved");
  if ((!peer.isEmpty() && c["peer"].toString() != peer) ||
      (tracksOnly && c["entity"].toString() != "tracks"))
    return outcome("skipped", "Only the selected phone's song choices are included");
  if (!s->rows("SELECT key FROM sync_dirty WHERE entity=? AND key=? LIMIT 1", {c["entity"], c["key"]}).isEmpty())
    return outcome("stale", "Library changed; review this choice again");
  const auto latest = s->rows("SELECT revision,payload FROM sync_entities WHERE entity=? AND key=?",
                              {c["entity"], c["key"]}).value(0).toMap();
  if (latest["revision"] != c["revision"] ||
      (expectedRevision >= 0 && expectedRevision != c["revision"].toLongLong()) ||
      (!expectedPhone.isEmpty() && expectedPhone != c["remote"].toString())) {
    s->exec("UPDATE sync_conflicts SET local=?,revision=? WHERE id=?",
            {latest["payload"], latest["revision"], id});
    return outcome("stale", "Library changed; review this choice again");
  }
  if (!s->db().transaction()) return outcome("error", "Cannot begin the library update");
  try {
    QString why;
    const auto payload = decode(c[usePhone ? "remote" : "local"].toByteArray());
    if (!s->exec("UPDATE sync_control SET applying=1 WHERE id=1") ||
        !apply(c["entity"].toString(), c["key"].toString(), payload, &why))
      throw std::runtime_error(why.isEmpty() ? "Cannot apply the library choice" : why.toStdString());
    commitEntity(c["entity"].toString(), c["key"].toString(), payload,
                 usePhone ? c["peer"].toString() : s->setting("libraryIdentity").toString(), true);
    if (!s->exec("DELETE FROM sync_conflicts WHERE id=?", {id}) ||
        !s->exec("UPDATE sync_control SET applying=0 WHERE id=1") || !s->db().commit())
      throw std::runtime_error("Cannot commit the library choice");
    return outcome("resolved");
  } catch (const std::exception &error) {
    s->db().rollback();
    return outcome("error", QString::fromUtf8(error.what()));
  }
}

void SyncManager::resolve(const QString &id, bool usePhone, qint64 expectedRevision, const QString &expectedPhone) {
  if (maintenance() || exchanging || resolving) { emit error("Wait for the current task to finish"); return; }
  if (preparing || scopedPreparing || hasNonCounterDirty()) {
    prepare(); emit error("Preparing the latest library changes; review this choice again shortly"); return;
  }
  emit aboutToApply();
  const auto result = resolveConflict(id, usePhone, expectedRevision, expectedPhone);
  if (result["status"] == "resolved") emit applied();
  else if (result["status"] != "missing") emit error(result["message"].toString());
  emit conflictsChanged();
  emitStatus(true);
}

void SyncManager::resolveMany(const QVariantList &snapshots, bool usePhone) {
  if (snapshots.isEmpty()) return;
  if (maintenance() || preparing || scopedPreparing || exchanging || resolving) { emit error("Wait for the current task to finish"); return; }
  if (hasNonCounterDirty()) {
    prepare(); emit error("Preparing the latest library changes; review these choices again shortly"); return;
  }
  const auto peer = snapshots.first().toMap()["peer"].toString();
  if (peer.isEmpty()) { emit error("Select song choices for one paired phone"); return; }
  startResolutions(snapshots, usePhone, peer);
}

void SyncManager::cancelResolutions() { resolutionCancelled = true; }

void SyncManager::startResolutions(const QVariantList &snapshots, bool usePhone,
                                   const QString &peer, QSslSocket *socket) {
  struct Batch { QVariantList rows, results; qsizetype next = 0; int resolved = 0, skipped = 0, failed = 0; QSet<QString> ids; QElapsedTimer progress; };
  auto batch = std::make_shared<Batch>();
  batch->rows = snapshots;
  batch->progress.start();
  QPointer<QSslSocket> connection(socket);
  const bool remote = socket != nullptr;
  auto timer = new QTimer(this);
  timer->setSingleShot(true);
  resolving = true; resolutionCancelled = false;
  progressValue = snapshots.isEmpty() ? 1.0 : 0.0;
  resolutionResult = {{"resolved", 0}, {"skipped", 0}, {"failed", 0}, {"total", snapshots.size()}, {"cancelled", false}, {"message", "Applying song choices"}};
  message = "Applying song choices";
  emit aboutToApply();
  emit resolutionProgressChanged();
  emitStatus(true);
  connect(timer, &QTimer::timeout, this, [this, timer, batch, connection, peer, remote, usePhone] {
    const bool interrupted = closing || resolutionCancelled || maintenance() ||
        (remote && (!connection || connection->state() == QAbstractSocket::UnconnectedState));
    QElapsedTimer slice; slice.start();
    int processed = 0;
    if (!interrupted) while (batch->next < batch->rows.size()) {
      const auto row = batch->rows[batch->next++].toMap();
      const auto id = row["id"].toString();
      const auto phone = row.contains("phoneVersion") ? row["phoneVersion"].toString() : row["remote"].toString();
      QVariantMap result;
      if (id.isEmpty() || !row.contains("revision") || row["revision"].toLongLong() < 0 || phone.isEmpty() || batch->ids.contains(id))
        result = {{"id", id}, {"status", "skipped"}, {"message", "Missing or duplicate review baseline"}};
      else { batch->ids.insert(id); result = resolveConflict(id, usePhone, row["revision"].toLongLong(), phone, peer, true); }
      const auto status = result["status"].toString();
      if (status == "resolved") ++batch->resolved;
      else if (status == "error") ++batch->failed;
      else ++batch->skipped;
      batch->results << result;
      if (++processed >= 8 || slice.elapsed() >= 5) break;
    }
    const bool finished = interrupted || batch->next == batch->rows.size();
    resolutionResult = {{"resolved", batch->resolved}, {"skipped", batch->skipped}, {"failed", batch->failed},
        {"total", batch->rows.size()}, {"cancelled", interrupted},
        {"message", QString("%1 song choices applied · %2 skipped · %3 failed%4").arg(batch->resolved).arg(batch->skipped).arg(batch->failed).arg(interrupted ? " · remaining choices kept" : "")}};
    message = finished ? resolutionResult["message"].toString() : QString("Applying song choices · %1/%2").arg(batch->next).arg(batch->rows.size());
    if (finished) {
      resolving = false;
      progressValue = -1;
      timer->deleteLater();
      if (batch->resolved) emit applied();
      emit conflictsChanged();
      emit resolutionProgressChanged();
      emitStatus(true);
      if (connection) reply(connection, 200, {{"results", batch->results}, {"summary", resolutionResult}});
      if (hasNonCounterDirty()) QTimer::singleShot(15, this, &SyncManager::prepare);
    } else {
      progressValue = batch->rows.isEmpty() ? 1.0 : qBound(0.0, double(batch->next) / double(batch->rows.size()), 1.0);
      if (batch->progress.elapsed() >= 150) {
        batch->progress.restart(); emit resolutionProgressChanged(); emitStatus(false);
      }
      timer->start(0);
    }
  });
  timer->start(0);
}
QVariantList SyncManager::mergeEqPresets(const QVariantList &local, const QVariantList &remote) {
  QMap<QString, QVariantMap> byId;
  QStringList idOrder;
  auto ingest = [&](const QVariantList &source) {
    for (const auto &v : source) {
      const auto raw = v.toMap();
      const QString id = raw.value("id").toString().trimmed();
      if (id.isEmpty()) continue;
      const QString name = raw.value("name").toString().trimmed();
      const bool deleted = raw.value("deleted").toBool();
      if (!deleted && name.isEmpty()) continue;
      const qint64 updatedAt = raw.value("updatedAt").toLongLong();
      const auto rawGains = raw.value("gains").toList();
      QVariantList gains;
      gains.reserve(10);
      for (int i = 0; i < 10; ++i) {
        const double g = i < rawGains.size() ? rawGains[i].toDouble() : 0.0;
        gains << (std::isfinite(g) ? std::clamp(g, -12.0, 12.0) : 0.0);
      }
      QVariantMap item{{"id", id}, {"name", name}, {"gains", gains}, {"updatedAt", updatedAt}, {"deleted", deleted}};
      if (!byId.contains(id)) idOrder << id;
      const auto prev = byId.value(id);
      const qint64 prevAt = prev.value("updatedAt").toLongLong();
      if (!byId.contains(id) || updatedAt > prevAt || (updatedAt == prevAt && prev.value("deleted").toBool() && !deleted)) {
        byId.insert(id, item);
      }
    }
  };
  ingest(local);
  ingest(remote);
  QMap<QString, QVariantMap> activeByName;
  QVariantList tombstones;
  for (const auto &id : idOrder) {
    const auto item = byId.value(id);
    if (item.value("deleted").toBool()) {
      tombstones << item;
      continue;
    }
    const QString key = item.value("name").toString().toLower();
    if (!activeByName.contains(key) || item.value("updatedAt").toLongLong() > activeByName.value(key).value("updatedAt").toLongLong()) {
      activeByName.insert(key, item);
    }
  }
  QVariantList active;
  active.reserve(activeByName.size());
  for (auto it = activeByName.cbegin(); it != activeByName.cend(); ++it) active << it.value();
  std::sort(active.begin(), active.end(), [](const QVariant &a, const QVariant &b) {
    return a.toMap().value("name").toString().compare(b.toMap().value("name").toString(), Qt::CaseInsensitive) < 0;
  });
  QVariantList merged = tombstones;
  merged.append(active);
  return merged;
}
QVariantMap SyncManager::mergeEqState(const QVariantMap &local, const QVariantMap &remote,
                                      const QVariantList &mergedPresets) {
  auto normalize = [](const QVariantMap &raw) -> QVariantMap {
    const auto rawGains = raw.value("gains").toList();
    QVariantList gains;
    gains.reserve(10);
    for (int i = 0; i < 10; ++i) {
      const double g = i < rawGains.size() ? rawGains[i].toDouble() : 0.0;
      gains << (std::isfinite(g) ? std::clamp(g, -12.0, 12.0) : 0.0);
    }
    const QString preset = raw.value("preset").toString().trimmed();
    return {
        {"enabled", raw.value("enabled").toBool()},
        {"preset", preset.isEmpty() ? QStringLiteral("Flat") : preset},
        {"gains", gains},
        {"updatedAt", qMax<qint64>(0, raw.value("updatedAt").toLongLong())},
    };
  };
  const auto l = normalize(local);
  QVariantMap win = l;
  if (!remote.isEmpty()) {
    const auto r = normalize(remote);
    if (r.value("updatedAt").toLongLong() > l.value("updatedAt").toLongLong()) win = r;
  }
  // if the selected custom preset got updated or deleted remotely keep the live eq config in sync with it
  const QString activeName = win.value("preset").toString();
  static const QStringList builtins{"Flat", "Bass Boost", "Rock", "Pop", "Classical", "Custom"};
  bool isBuiltin = false;
  for (const auto &b : builtins) {
    if (activeName.compare(b, Qt::CaseInsensitive) == 0) {
      isBuiltin = true;
      break;
    }
  }
  if (!isBuiltin) {
    bool foundActive = false;
    qint64 deletedAt = -1;
    for (const auto &v : mergedPresets) {
      const auto p = v.toMap();
      if (p.value("name").toString().compare(activeName, Qt::CaseInsensitive) != 0) continue;
      if (!p.value("deleted").toBool()) {
        foundActive = true;
        if (p.value("updatedAt").toLongLong() > win.value("updatedAt").toLongLong()) {
          win["gains"] = p.value("gains").toList();
          win["preset"] = p.value("name").toString();
        }
        break;
      } else {
        deletedAt = qMax(deletedAt, p.value("updatedAt").toLongLong());
      }
    }
    if (!foundActive && deletedAt >= 0) win["preset"] = QStringLiteral("Custom");
  }
  return win;
}
QVariantMap SyncManager::mergeShuffleBlacklist(const QVariantMap &local, const QVariantMap &remote) {
  auto normalize = [](const QVariantMap &raw) -> QVariantMap {
    QStringList tracks;
    QSet<QString> seenTracks;
    for (const auto &v : raw.value("tracks").toList()) {
      const QString id = v.toString().trimmed();
      if (id.isEmpty() || seenTracks.contains(id)) continue;
      seenTracks.insert(id);
      tracks << id;
    }
    QStringList artists;
    QSet<QString> seenArtists;
    for (const auto &v : raw.value("artists").toList()) {
      const QString name = v.toString().trimmed();
      const QString key = name.toLower();
      if (name.isEmpty() || seenArtists.contains(key)) continue;
      seenArtists.insert(key);
      artists << name;
    }
    return {
        {"tracks", tracks},
        {"artists", artists},
        {"updatedAt", qMax<qint64>(0, raw.value("updatedAt").toLongLong())},
    };
  };
  const auto l = normalize(local);
  if (remote.isEmpty()) return l;
  const auto r = normalize(remote);
  const qint64 localAt = l.value("updatedAt").toLongLong();
  const qint64 remoteAt = r.value("updatedAt").toLongLong();
  // union pre-existing lists on the first sync when neither device has recorded an edit timestamp yet
  if (localAt == 0 && remoteAt == 0) {
    QVariantList tracks;
    for (const auto &id : l.value("tracks").toStringList()) tracks << id;
    for (const auto &id : r.value("tracks").toStringList()) tracks << id;
    QVariantList artists;
    for (const auto &name : l.value("artists").toStringList()) artists << name;
    for (const auto &name : r.value("artists").toStringList()) artists << name;
    return normalize({{"tracks", tracks}, {"artists", artists}, {"updatedAt", 0}});
  }
  return remoteAt > localAt ? r : l;
}
