#include "app.h"
#include "artistsplit.h"
#include "foldertree.h"
#include "smartshuffle.h"
#include "m3u.h"
#include "tagcleanup.h"
#include "discordrpc.h"
#include "sourcetags.h"
#include "fileavailability.h"
#include "artworknetwork.h"
#include "thumbnailurls.h"
#include "stablemodel.h"
#include "directtransfer.h"
#include "youtubeplaylist.h"
#include "roundedart.h"
#include "updatenotifier.h"
#include "fontmanager.h"
#include "autoeq.h"
#include "scrobbler.h"
#include "lyrics.h"
#include "spotify.h"
#include "youtubeinnertube.h"
#include "youtubedownload.h"
#include <QBuffer>
#include <QDateTime>
#include <QJsonDocument>
#include <QJsonObject>
#include <QNetworkReply>
#include <QEventLoop>
#include <QTcpServer>
#include <QTcpSocket>
#include <QSslSocket>
#include <QSslCipher>
#include <QMessageAuthenticationCode>
#include <QtEndian>
#include <QUrlQuery>
#include <QFileInfo>
#include <QQmlApplicationEngine>
#include <QQmlContext>
#include <QQuickStyle>
#include <QQuickWindow>
#include <QQuickItem>
#include <QMouseEvent>
#include <QWheelEvent>
#include <QApplication>
#include <QTemporaryDir>
#include <QQmlEngine>
#include <QQmlComponent>
#include <QElapsedTimer>
#include <QThread>
#include <QImage>
#include <QJSValue>
#include <clocale>
#include <cstdio>
#define CHECK(x) do { if (!(x)) { qFatal("Check failed at line %d: %s", __LINE__, #x); } } while (0)
int main(int argc, char **argv) {
  qputenv("SILLYPLAYER_NO_AUTO_RECOVERY", "1");
  QApplication gui(argc, argv);
  std::setlocale(LC_NUMERIC, "C");
  CHECK(splitArtists("ANGUISH, EXILED, Elfass") == (QStringList{"ANGUISH", "EXILED", "Elfass"}));
  CHECK(splitArtists("Artist A (feat. Artist B, Artist C)") == (QStringList{"Artist A", "Artist B", "Artist C"}));
  CHECK(splitArtists("Artist A / Artist B") == (QStringList{"Artist A", "Artist B"}));
  CHECK(splitArtists("AC/DC") == (QStringList{"AC/DC"}));
  CHECK(splitArtists("Simon & Garfunkel") == (QStringList{"Simon & Garfunkel"}));
  CHECK(splitArtists("ANGUISH, anguish") == (QStringList{"ANGUISH"}));
  CHECK(cleanSongTitle("Midnight City (Official Audio)") == "Midnight City");
  CHECK(cleanSongTitle("Midnight City (Official Music Video) [HD]") == "Midnight City");
  CHECK(cleanSongTitle("Midnight City [Lyrics]") == "Midnight City");
  CHECK(cleanSongTitle("Midnight City | Official Video") == "Midnight City");
  CHECK(cleanSongTitle("Midnight City (Remix) (Official Audio)") == "Midnight City (Remix)");
  CHECK(cleanSongTitle("(Official Video)") == "(Official Video)");
  {
    const QVariantList sample{
        QVariantMap{{"path", "/music/one.mp3"}, {"title", "One"}, {"artist", "Artist A"}, {"duration", 123.6}},
        QVariantMap{{"path", "/music/two.flac"}, {"title", "Two"}, {"artist", "Unknown artist"}, {"duration", 200.0}},
    };
    const QString m3u = formatM3u(sample);
    CHECK(m3u.startsWith("#EXTM3U\n"));
    const auto parsed = parseM3u(QString(QChar(0xFEFF)) + m3u, "/music");
    CHECK(parsed.size() == 2);
    CHECK(parsed[0].path == "/music/one.mp3");
    CHECK(parsed[0].artist == "Artist A");
    CHECK(parsed[0].title == "One");
    CHECK(parsed[0].duration == 124);
    CHECK(parsed[1].path == "/music/two.flac");
    CHECK(parsed[1].artist.isEmpty());
    CHECK(parsed[1].title == "Two");
  }
  {
    const QByteArray frame = DiscordRpc::encodeFrame(1, R"({"ok":true})");
    CHECK(frame.size() == 8 + 11);
    const auto playingPayload = DiscordRpc::buildActivityPayload(
        {{"title", "Song A"}, {"artist", "Artist B"}, {"album", "Album C"},
         {"videoId", "dQw4w9WgXcQ"}, {"speed", 1.25}, {"nightcore", true}},
        true, 30.0, 180.0, 1000000, 42, "n1");
    const auto activity = playingPayload["args"].toMap()["activity"].toMap();
    CHECK(activity["type"].toInt() == 2);
    CHECK(activity["status_display_type"].toInt() == 2);
    CHECK(activity["details"].toString() == "Song A");
    CHECK(activity["state"].toString() == QString::fromUtf8("Artist B · 1.25× Nightcore"));
    CHECK(activity["assets"].toMap()["large_image"].toString() == "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg");
    CHECK(activity["buttons"].toList().size() == 1);
    CHECK(activity["buttons"].toList().first().toMap()["label"].toString() == "Listen on YouTube");
    CHECK(activity["timestamps"].toMap()["start"].toLongLong() == 970000);
    CHECK(activity["timestamps"].toMap()["end"].toLongLong() == 1150000);
    const auto pausedPayload = DiscordRpc::buildActivityPayload(
        {{"title", "Song A"}, {"artist", "Artist B"}}, false, 30.0, 180.0, 1000000, 42, "n2");
    const auto pausedAct = pausedPayload["args"].toMap()["activity"].toMap();
    CHECK(!pausedAct.contains("timestamps"));
    CHECK(pausedAct["state"].toString().contains("Paused"));
    CHECK(pausedAct["assets"].toMap()["large_image"].toString() == "sillyplayer");
    CHECK(!pausedAct.contains("buttons"));

    // rpcCoverUrl is used for local tracks without a youtube videoId
    const auto rpcCoverPayload = DiscordRpc::buildActivityPayload(
        {{"title", "G.H.O.S.T."}, {"artist", "Yuta Imai"}, {"rpcCoverUrl", "https://is1-ssl.mzstatic.com/image/thumb/x/600x600bb.jpg"}},
        true, 5.0, 180.0, 1000000, 42, "n3");
    CHECK(rpcCoverPayload["args"].toMap()["activity"].toMap()["assets"].toMap()["large_image"].toString()
          == "https://is1-ssl.mzstatic.com/image/thumb/x/600x600bb.jpg");

    // query cleanup splits Artist - Title and strips feat/Official Audio junk
    const auto [qArtist, qTitle] = DiscordRpc::normalizeQueryArtistTitle(
        QString::fromUtf8("Yuta Imai feat. 重音テト - G.H.O.S.T. (Official Audio)"), "Unknown artist");
    CHECK(qArtist == "Yuta Imai");
    CHECK(qTitle == "G.H.O.S.T.");

    // iTunes and Deezer cover parsers pick matching tracks and skip unrelated hits
    const QByteArray itunesJson = R"({"results":[
      {"trackName":"Totally Unrelated","artistName":"Someone Else","artworkUrl100":"https://is1-ssl.mzstatic.com/wrong/100x100bb.jpg"},
      {"trackName":"G.H.O.S.T.","artistName":"Yuta Imai","artworkUrl100":"https://is1-ssl.mzstatic.com/right/100x100bb.jpg"}
    ]})";
    CHECK(DiscordRpc::parseItunesCoverUrl(itunesJson, "G.H.O.S.T.", "Yuta Imai")
          == "https://is1-ssl.mzstatic.com/right/600x600bb.jpg");
    const QByteArray deezerJson = R"({"data":[
      {"title":"G.H.O.S.T.","artist":{"name":"Yuta Imai"},"album":{"cover_big":"https://e-cdns-images.dzcdn.net/images/cover/abc/500x500.jpg"}}
    ]})";
    CHECK(DiscordRpc::parseDeezerCoverUrl(deezerJson, "G.H.O.S.T.", "Yuta Imai")
          == "https://e-cdns-images.dzcdn.net/images/cover/abc/500x500.jpg");

    // source attribution extraction handles sillyplayer comments, purl tags, and yt-dlp filenames
    const auto fromComment = extractSourceMetadata(
        {QString::fromUtf8("https://www.youtube.com/watch?v=dQw4w9WgXcQ · Uploader: Rick · Original title: Never Gonna Give You Up")},
        "renamed.mp3");
    CHECK(fromComment["videoId"].toString() == "dQw4w9WgXcQ");
    CHECK(fromComment["sourceProvider"].toString() == "youtube");
    CHECK(fromComment["uploader"].toString() == "Rick");
    const auto fromFilename = extractSourceMetadata({}, "Yuta Imai - G.H.O.S.T. [aBcDeFgHiJk] 1234abcd.opus");
    CHECK(fromFilename["videoId"].toString() == "aBcDeFgHiJk");
    CHECK(fromFilename["sourceUrl"].toString() == "https://www.youtube.com/watch?v=aBcDeFgHiJk");
    const auto fromSc = extractSourceMetadata({"https://soundcloud.com/artist/track"}, "track.mp3");
    CHECK(fromSc["sourceProvider"].toString() == "soundcloud");
  }
  {
    const auto key = QCryptographicHash::hash("paired", QCryptographicHash::Sha256);
    auto probe = QByteArray::fromHex("5350323f000000006553f100000102030405060708090a0b0c0d0e0f4198f5cfe0992f8ac2f1912d1ff5a781d5c4d1b3a9dc177d3ad60ddcf350f57e");
    const auto reply = SyncManager::discoveryReplyPayload(probe, key, 43817, 1700000000);
    CHECK(reply.toHex() == "53503221ab2984549414d8969fd36ed77df29107c56fae0ba0d81df607b845f84e68896c4e1a");
    CHECK(SyncManager::discoveryReplyPayload(probe, key, 43817, 1700000121).isEmpty());
    probe[12] ^= 1;
    CHECK(SyncManager::discoveryReplyPayload(probe, key, 43817, 1700000000).isEmpty());
  }
  if(argc==4 && QString::fromLocal8Bit(argv[1])=="--art-cache-probe") {
    ArtworkNetworkFactory factory(QString::fromLocal8Bit(argv[2]));
    QScopedPointer<QNetworkAccessManager> manager(factory.create(nullptr));
    auto reply=manager->get(QNetworkRequest(QUrl(QString::fromLocal8Bit(argv[3]))));
    QEventLoop loop; QObject::connect(reply,&QNetworkReply::finished,&loop,&QEventLoop::quit);
    QTimer::singleShot(10000,&loop,&QEventLoop::quit); loop.exec();
    return reply->isFinished() && reply->error()==QNetworkReply::NoError &&
      reply->attribute(QNetworkRequest::SourceIsFromCacheAttribute).toBool() &&
      !QImage::fromData(reply->readAll()).isNull() ? 0 : 1;
  }
  QTemporaryDir dir;
  CHECK(dir.isValid());
  const auto database = dir.path()+"/library.sqlite3";
  {
    const auto now = QDateTime::currentDateTimeUtc();
    QFile log(dir.filePath("test-errors.log"));
    ErrorLog errors(log.fileName());
    for (int i = 0; i < 100; ++i)
      errors.record("download", "HTTP Error 403 https://example.org/?token=secret /home/private", now);
    CHECK(log.open(QIODevice::ReadOnly));
    const auto recorded = log.readAll();
    log.close();
    CHECK(recorded.count("HTTP 403") == 1 && !recorded.contains("secret") && !recorded.contains("private"));
    CHECK(log.open(QIODevice::Append));
    log.write(recorded.repeated(2000));
    log.close();
    errors.record("playback", "unknown format", now);
    CHECK(log.size() <= 65536);
    QFile copy(dir.filePath("export.txt"));
    CHECK(errors.exportTo(copy.fileName()) && copy.open(QIODevice::ReadOnly));
    CHECK(copy.size() <= 65536 && copy.readAll().contains("playback | unknown format"));
    errors.clean(now.addDays(8));
    CHECK(!log.exists());
  }
  {
    Store store(dir.path()+"/local-sync.sqlite3");
    SyncManager sync(&store, nullptr, 0);
    sync.setEnabled(true);
    auto udp = sync.findChild<QUdpSocket *>();
    auto listener = sync.findChild<QTcpServer *>();
    CHECK(sync.enabled() && !sync.discoveryEnabled() && udp && udp->state() == QAbstractSocket::UnconnectedState);
    CHECK(listener && listener->serverAddress().isLoopback());
    for (auto server : sync.findChildren<QTcpServer *>()) CHECK(server->serverAddress() != QHostAddress::AnyIPv4);
    sync.setDiscoveryEnabled(true);
    CHECK(udp->state() == QAbstractSocket::BoundState);
    auto waitFor = [&](auto condition, int limit = 3000) {
      QElapsedTimer timer;
      timer.start();
      while (!condition() && timer.elapsed() < limit) { gui.processEvents(); QThread::msleep(1); }
      return condition();
    };
    sync.pair(sync.addresses().first());
    const QUrlQuery link(QUrl(sync.pairingLink()));
    const auto token = link.queryItemValue("token");
    CHECK(!token.isEmpty());
    const auto device = QUuid::createUuid().toString(QUuid::WithoutBraces);
    const auto request = QJsonDocument(QJsonObject{{"deviceId", device}, {"name", "Phone"}, {"token", token}}).toJson(QJsonDocument::Compact);
    auto pair = [&] {
      QSslSocket client;
      client.setPeerVerifyMode(QSslSocket::VerifyNone);
      client.setProtocol(QSsl::TlsV1_2);
      client.connectToHostEncrypted("127.0.0.1", listener->serverPort());
      CHECK(waitFor([&] { return client.isEncrypted(); }));
      CHECK(client.peerCertificate().digest(QCryptographicHash::Sha256).toHex() == link.queryItemValue("fp").toLatin1());
      client.write("POST /sync/v1/pair HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\nContent-Length: " +
                   QByteArray::number(request.size()) + "\r\n\r\n" + request);
      CHECK(waitFor([&] { return client.state() == QAbstractSocket::UnconnectedState; }));
      return client.readAll();
    };
    const auto paired = pair();
    CHECK(paired.startsWith("HTTP/1.1 200") && sync.pairingLink().isEmpty());
    const auto credential = QJsonDocument::fromJson(paired.mid(paired.indexOf("\r\n\r\n") + 4)).object()["credential"].toString().toUtf8();
    CHECK(!credential.isEmpty() && pair().startsWith("HTTP/1.1 401"));
    const auto key = QCryptographicHash::hash(credential, QCryptographicHash::Sha256);
    QUdpSocket phone;
    QByteArray probe("SP2?");
    probe.append(QByteArray(24, 0));
    qToBigEndian(QDateTime::currentSecsSinceEpoch(), probe.data() + 4);
    probe += QMessageAuthenticationCode::hash(probe, key, QCryptographicHash::Sha256);
    auto sendProbe = [&](QByteArray packet) {
      CHECK(phone.writeDatagram(packet, QHostAddress::LocalHost, udp->localPort()) == packet.size());
      return waitFor([&] { return phone.hasPendingDatagrams(); }, 150);
    };
    CHECK(!sendProbe("unpaired"));
    CHECK(sendProbe(probe));
    QByteArray answer(38, 0);
    CHECK(phone.readDatagram(answer.data(), answer.size()) == 38);
    CHECK(answer == SyncManager::discoveryReplyPayload(probe, key, listener->serverPort(), QDateTime::currentSecsSinceEpoch()));
    CHECK(!sendProbe(probe));
    sync.setDiscoveryEnabled(false);
    CHECK(udp->state() == QAbstractSocket::UnconnectedState && !store.setting("syncDiscovery", true).toBool());
    auto ping = [&](QByteArray credential) {
      QSslSocket client;
      client.setPeerVerifyMode(QSslSocket::VerifyNone);
      client.connectToHostEncrypted("127.0.0.1", listener->serverPort());
      CHECK(waitFor([&] { return client.isEncrypted(); }));
      CHECK(client.sessionCipher().name().contains("GCM") || client.sessionCipher().name().contains("CHACHA20"));
      client.write("GET /sync/v1/ping HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer " + credential + "\r\nConnection: close\r\n\r\n");
      CHECK(waitFor([&] { return client.canReadLine(); }));
      return client.readLine();
    };
    CHECK(ping("invalid").contains("401"));
    CHECK(ping(credential).contains("200"));
    const QByteArray audio(4 * 1024 * 1024, 's');
    const auto hash = QCryptographicHash::hash(audio, QCryptographicHash::Sha256).toHex();
    QFile blob(dir.path()+"/sync-stream.bin");
    CHECK(blob.open(QIODevice::WriteOnly) && blob.write(audio) == audio.size());
    blob.close();
    CHECK(store.exec("INSERT INTO sync_blobs(hash,path,size,mtime,kind) VALUES(?,?,?,?,?)",
                     {QString::fromLatin1(hash), blob.fileName(), audio.size(), QFileInfo(blob).lastModified().toMSecsSinceEpoch(), "audio"}));
    for (const bool discoverable : {false, true}) {
      sync.setDiscoveryEnabled(discoverable);
      QSslSocket client;
      client.setPeerVerifyMode(QSslSocket::VerifyNone);
      client.connectToHostEncrypted("127.0.0.1", listener->serverPort());
      CHECK(waitFor([&] { return client.isEncrypted(); }));
      QElapsedTimer elapsed;
      elapsed.start();
      client.write("GET /sync/v1/blobs/" + hash + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer " + credential + "\r\nX-Stream-Blob: 1\r\nConnection: close\r\n\r\n");
      CHECK(waitFor([&] { return client.state() == QAbstractSocket::UnconnectedState; }));
      const auto response = client.readAll();
      CHECK(response.mid(response.indexOf("\r\n\r\n") + 4) == audio);
      qInfo("Loopback TLS 4 MiB with discovery %s in %lld ms", discoverable ? "on" : "off", static_cast<long long>(elapsed.elapsed()));
    }
    sync.revoke(device);
    probe.resize(28);
    probe[12] ^= 1;
    probe += QMessageAuthenticationCode::hash(probe, key, QCryptographicHash::Sha256);
    CHECK(!sendProbe(probe));
    CHECK(ping(credential).contains("401"));
    sync.setEnabled(false);
    CHECK(!listener->isListening() && udp->state() == QAbstractSocket::UnconnectedState);
  }
  {
    const auto folder=dir.path()+"/music"; CHECK(QDir().mkpath(folder));
    const auto path=folder+"/existing.mp3";
    QFile audio(path); CHECK(audio.open(QIODevice::WriteOnly)); audio.write("fixture"); audio.close();
    QVariantMap root{{"path",folder},{"device",storageIdentity(folder)}};
    QVariantMap track{{"path",path},{"deleted",false},{"mergedInto",""}};
    CHECK(fileAvailability(track,{root})=="Available");
    track["path"]=folder+"/absent.mp3";
    CHECK(fileAvailability(track,{root})=="Missing");
    root["device"]="different-volume";
    CHECK(fileAvailability(track,{root})=="Storage unavailable");
    track["path"]=path;
    CHECK(fileAvailability(track,{root})=="Available");
    track["deleted"]=true; CHECK(fileAvailability(track,{root})=="Excluded");
    track["deleted"]=false;track["path"]="sync://remote";
    CHECK(fileAvailability(track,{root})=="Unresolved");
    Store store(dir.path()+"/removal.sqlite3"); Library library(&store,dir.path()+"/removal-cache");
    CHECK(store.exec("INSERT INTO tracks(id,path,title,managed) VALUES('keep',?,'Keep',1),('absent','/offline/song.mp3','Absent',1)",{path}));
    CHECK(store.exec("INSERT INTO likes VALUES('keep')"));
    CHECK(store.exec("CREATE TRIGGER refuse_removal BEFORE UPDATE ON tracks WHEN NEW.id='absent' BEGIN SELECT RAISE(ABORT,'fixture'); END"));
    CHECK(!library.removeRecords({"keep","absent"}));
    CHECK(!library.track("keep")["deleted"].toBool());
    CHECK(store.exec("DROP TRIGGER refuse_removal"));
    CHECK(library.removeRecords({"keep","absent","unknown"}));
    CHECK(library.tracks().isEmpty()); CHECK(QFileInfo(path).isFile());
    CHECK(store.rows("SELECT * FROM likes").size()==1);
  }
  {
    const auto folder=dir.path()+"/scan", nested=folder+"/SillyPlayer";
    CHECK(QDir().mkpath(nested));
    QProcess ffmpeg; ffmpeg.start("ffmpeg",{"-v","error","-f","lavfi","-i","sine=frequency=440:duration=0.1",nested+"/tone.wav"});
    CHECK(ffmpeg.waitForFinished(10000) && ffmpeg.exitCode()==0);
    Store store(dir.path()+"/scan.sqlite3");
    CHECK(store.exec("INSERT INTO roots(id,path,device) VALUES('outer',?,?),('inner',?,?)",{folder,storageIdentity(folder),nested,storageIdentity(nested)}));
    Library library(&store,dir.path()+"/scan-cache");
    auto scanDone=[&] { QElapsedTimer timer;timer.start(); do {gui.processEvents();QThread::msleep(5);} while((library.scanning() || library.status().isEmpty()) && timer.elapsed()<15000); CHECK(!library.scanning()); };
    scanDone(); CHECK(library.tracks().size()==1); CHECK(library.detailStatus().contains("1 refreshed, 0 unchanged")); CHECK(library.status().contains("Added 1 song"));
    const auto id=library.tracks().first().toMap()["id"].toString();
    CHECK(store.exec("UPDATE tracks SET managed=1 WHERE id=?",{id}));
    library.rescan();scanDone(); CHECK(library.tracks().size()==1); CHECK(library.detailStatus().contains("1 refreshed, 0 unchanged")); CHECK(library.status().contains("Updated 1 song"));
    CHECK(store.exec("CREATE TRIGGER fail_scan BEFORE UPDATE ON tracks BEGIN SELECT RAISE(ABORT,'scan failure'); END"));
    // unchanged rescan must not execute any UPDATE tracks or bump writeSerial
    const quint64 serialBeforeNoop = store.writeSerial();
    library.rescan();scanDone();
    CHECK(!library.status().startsWith("Scan not saved"));
    CHECK(store.writeSerial() == serialBeforeNoop);
    CHECK(store.exec("DROP TRIGGER fail_scan"));
    // when a real track change is required, a trigger abort must roll back cleanly and report Scan not saved
    CHECK(store.exec("UPDATE tracks SET available=0 WHERE id=?",{id}));
    CHECK(store.exec("CREATE TRIGGER fail_scan BEFORE UPDATE ON tracks BEGIN SELECT RAISE(ABORT,'scan failure'); END"));
    const auto before=store.rows("SELECT * FROM tracks");
    library.rescan();scanDone();
    CHECK(library.status().startsWith("Scan not saved")); CHECK(store.rows("SELECT * FROM tracks")==before);
    CHECK(store.exec("DROP TRIGGER fail_scan"));
    CHECK(store.exec("UPDATE tracks SET available=1 WHERE id=?",{id}));
    CHECK(QFile::rename(nested+"/tone.wav",nested+"/renamed.wav"));
    library.rescan();scanDone(); CHECK(library.track(id)["available"].toBool());
    CHECK(library.track(id)["path"].toString()==nested+"/renamed.wav");
    CHECK(QFile::rename(nested+"/renamed.wav",dir.path()+"/temporarily-away.wav"));
    library.rescan();scanDone(); CHECK(!library.track(id)["deleted"].toBool());
    CHECK(library.detailStatus().contains("1 missing") && library.status().contains("1 missing"));
    CHECK(!store.rows("SELECT * FROM track_roots WHERE track=?",{id}).isEmpty());
    CHECK(store.exec("UPDATE roots SET device='different-volume'"));
    library.rescan();scanDone(); CHECK(!library.track(id)["deleted"].toBool()); CHECK(library.detailStatus().contains("1 storage unavailable") && library.status().contains("1 folder unavailable"));
    CHECK(library.removeRecords({id})); library.rescan();scanDone(); CHECK(library.tracks().isEmpty()); CHECK(QFileInfo(dir.path()+"/temporarily-away.wav").isFile());
  }
  QString playlist;
  {
    Store store(database);
    CHECK(store.exec("INSERT INTO tracks(id,path,title) VALUES('a','/fixture/a','First'),('b','/fixture/b','Second')"));
    App app(&store, dir.path()+"/cache");
    playlist=app.createCollection("Test", "playlist");
    CHECK(!playlist.isEmpty());
    int notifications=0;
    QObject::connect(&app,&App::collectionsChanged,[&]{++notifications;});
    CHECK(app.addToCollection(playlist,"a",false)=="added");
    CHECK(app.collectionTracks(playlist).size()==1);
    CHECK(app.addToCollection(playlist,"a",false)=="duplicate");
    auto result=app.addTracksToCollection(playlist,{"a","b","b"},"skip");
    CHECK(result["added"].toInt()==1 && result["skipped"].toInt()==2);
    CHECK(app.collectionTracks(playlist)[1].toMap()["id"]=="b");
    CHECK(app.collections()[0].toMap()["count"].toInt()==2);
    CHECK(notifications==2);
    CHECK(app.addToCollection("liked","a",false)=="added");
    CHECK(app.addToCollection("liked","a",false)=="added");
    CHECK(store.exec("CREATE TRIGGER reject_collection BEFORE INSERT ON collections WHEN NEW.name='Reject' BEGIN SELECT RAISE(ABORT,'fixture'); END"));
    CHECK(app.createCollection("Reject","playlist").isEmpty());
    CHECK(app.addTracksToCollection("missing",{"a"},"skip")["status"]=="error");
    CHECK(app.addToCollection("missing","a",false)=="error");
    // write failure needs to rollback
    CHECK(store.exec("CREATE TRIGGER reject_member BEFORE INSERT ON members WHEN NEW.track='b' BEGIN SELECT RAISE(ABORT,'fixture'); END"));
    const auto empty=app.createCollection("Rollback", "playlist");
    CHECK(app.addTracksToCollection(empty,{"a","b"},"skip")["status"]=="error");
    CHECK(app.collectionTracks(empty).isEmpty());
    CHECK(store.exec("DROP TRIGGER reject_member"));
  }
  {
    Store store(database);
    App app(&store,dir.path()+"/cache");
    CHECK(app.collectionTracks(playlist).size()==2);
  }
  {
    Store store(dir.path()+"/bulk-removal.sqlite3");
    CHECK(store.exec("INSERT INTO tracks(id,path,title) VALUES('a','/offline/a','A'),('b','/offline/b','B')"));
    App app(&store,dir.path()+"/bulk-cache");
    const auto collection=app.createCollection("Preserve","playlist");
    CHECK(app.addToCollection(collection,"a",false)=="added");
    CHECK(app.addToCollection(collection,"b",false)=="added");
    CHECK(app.addToCollection("liked","a",false)=="added");
    auto removed=app.removeLibraryTracks({"a","unknown","a"});
    CHECK(removed["removed"].toInt()==1 && removed["failures"].toList().size()==1);
    CHECK(store.rows("SELECT * FROM members WHERE track='a'").size()==1);
    CHECK(store.rows("SELECT * FROM likes WHERE track='a'").size()==1);
    CHECK(app.collectionTracks(collection).size()==1);
    CHECK(store.exec("INSERT INTO tracks(id,path,title,mergedInto) VALUES('alias','/offline/alias','Alias','b')"));
    app.libraryTools.findMissing(); QElapsedTimer check;check.start();
    while(app.libraryTools.busy() && check.elapsed()<10000) {gui.processEvents();QThread::msleep(5);}
    CHECK(!app.libraryTools.busy());CHECK(app.libraryTools.missing().size()==1);
    CHECK(app.libraryTools.missing().first().toMap()["id"]=="b");
  }
  CHECK(thumbnailCandidates("broken metadata", "dQw4w9WgXcQ").first().contains("hqdefault.jpg"));
  CHECK(thumbnailCandidates("", "dQw4w9WgXcQ").size()==3);
  CHECK(thumbnailCandidates("//i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg").first().startsWith("https:"));
  CHECK(thumbnailCandidates("https://example.org/image.jpg").size()==1);
  const auto signedCover = QString("https://example.org/cover.jpg?signature=keep");
  const auto result = Online::normalizeResult({{"provider","youtube"},{"id","dQw4w9WgXcQ"},{"thumbnail",signedCover}});
  const auto candidates = result.value("thumbnailCandidates").toStringList();
  CHECK(candidates.first().endsWith("/hqdefault.jpg") && candidates.contains(signedCover));
  ArtworkNetworkFactory network(dir.path()+"/http-cache");
  QQmlEngine engine;
  engine.setNetworkAccessManagerFactory(&network);
  QQmlComponent component(&engine, QUrl("qrc:/qml/RemoteThumbnail.qml"));
  CHECK(component.isReady());
  QScopedPointer<QObject> image(component.create());
  CHECK(image);
  image->setProperty("width",120); image->setProperty("height",80);
  auto waitStatus=[&](int status) {
    QElapsedTimer timer;timer.start();
    while(image->property("status").toInt()!=status && timer.elapsed()<20000) {
      gui.processEvents();QThread::msleep(5);
    }
    return image->property("status").toInt()==status;
  };
  QImage fixture(16,16,QImage::Format_RGB32);fixture.fill(Qt::red);
  const auto file=dir.path()+"/art.png";CHECK(fixture.save(file));
  image->setProperty("candidates",QStringList{QUrl::fromLocalFile(dir.path()+"/missing.png").toString(),QUrl::fromLocalFile(file).toString()});
  CHECK(waitStatus(1));
  image->setProperty("candidates",QStringList{QUrl::fromLocalFile(dir.path()+"/missing-again.png").toString()});
  CHECK(waitStatus(3));
  image->setProperty("candidates",QStringList{QUrl::fromLocalFile(file).toString()});
  CHECK(waitStatus(1));
  {
    QTcpServer server; CHECK(server.listen(QHostAddress::LocalHost));
    int cacheRequests=0, concurrent=0, peakConcurrent=0;
    QByteArray png; QBuffer buffer(&png); buffer.open(QIODevice::WriteOnly); CHECK(fixture.save(&buffer,"PNG"));
    QObject::connect(&server,&QTcpServer::newConnection,[&] {
      while(server.hasPendingConnections()) {
        auto socket=server.nextPendingConnection();
        QObject::connect(socket,&QTcpSocket::readyRead,socket,[socket,png,&cacheRequests,&concurrent,&peakConcurrent] {
          const auto request=socket->readAll();
          if(request.contains("/cache")) ++cacheRequests;
          if(request.contains("/slow")) return;
          if(request.contains("/parallel")) {
            ++concurrent; peakConcurrent=std::max(peakConcurrent,concurrent);
            QTimer::singleShot(100,socket,[socket,png,&concurrent] {
              socket->write("HTTP/1.1 200 OK\r\nContent-Length: "+QByteArray::number(png.size())+"\r\nConnection: close\r\n\r\n"+png);
              --concurrent;socket->disconnectFromHost();
            }); return;
          }
          if(request.contains("/redirect")) socket->write("HTTP/1.1 302 Found\r\nLocation: /ok\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
          else if(request.contains("/404")) socket->write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
          else { const auto body=request.contains("/invalid")?QByteArray("invalid"):png; socket->write("HTTP/1.1 200 OK\r\nCache-Control: public, max-age=3600\r\nContent-Length: "+QByteArray::number(body.size())+"\r\nConnection: close\r\n\r\n"+body); }
          socket->disconnectFromHost();
        });
        QObject::connect(socket,&QTcpSocket::disconnected,socket,&QObject::deleteLater);
      }
    });
    const auto base=QString("http://127.0.0.1:%1").arg(server.serverPort());
    for(const auto &endpoint:QStringList{"/ok","/redirect","/404","/invalid","/slow"}) {
      image->setProperty("candidates",QStringList{base+endpoint,QUrl::fromLocalFile(file).toString()});
      CHECK(waitStatus(1));
    }
    image->setProperty("candidates",QStringList{base+"/cache"}); CHECK(waitStatus(1));
    CHECK(cacheRequests==1);
    QProcess probe; probe.start(QCoreApplication::applicationFilePath(),{"--art-cache-probe",dir.path()+"/http-cache",base+"/cache"});
    QElapsedTimer deadline;deadline.start();
    while(probe.state()!=QProcess::NotRunning && deadline.elapsed()<15000) {gui.processEvents();QThread::msleep(5);}
    CHECK(probe.state()==QProcess::NotRunning && probe.exitCode()==0); CHECK(cacheRequests==1);
    QList<QObject*> simultaneous;
    for(int i=0;i<12;++i) { auto row=component.create();CHECK(row); row->setProperty("candidates",QStringList{base+"/parallel?row="+QString::number(i)}); simultaneous<<row; }
    deadline.restart(); bool ready=false;
    while(!ready && deadline.elapsed()<15000) {gui.processEvents();QThread::msleep(5); ready=true;for(auto row:simultaneous)ready=ready && row->property("status").toInt()==1;}
    CHECK(ready);CHECK(peakConcurrent>=2 && peakConcurrent<=6);qDeleteAll(simultaneous);
    image->setProperty("candidates",QStringList{"http://127.0.0.1:1/unreachable",QUrl::fromLocalFile(file).toString()});CHECK(waitStatus(1));
    image->setProperty("candidates",QStringList{QString(base).replace("http:","https:")+"/tls",QUrl::fromLocalFile(file).toString()});CHECK(waitStatus(1));
    image->setProperty("candidates",QStringList{base+"/slow?obsolete"});
    image->setProperty("candidates",QStringList{base+"/ok?latest"}); CHECK(waitStatus(1));
  }
  if(qEnvironmentVariableIsSet("SILLYPLAYER_LIVE_ART_TEST")) {
    image->setProperty("candidates",thumbnailCandidates(qEnvironmentVariable("SILLYPLAYER_LIVE_ART_URL"), "dQw4w9WgXcQ"));
    CHECK(waitStatus(1));
  }
  {
    Store store(database);
    App app(&store,dir.path()+"/cache");
    CHECK(app.library.beginMaintenance());
    QQuickStyle::setStyle("Basic");
    qmlRegisterType<StableModel>("SillyPlayer",1,0,"StableListModel");
    qmlRegisterUncreatableType<Player>("SillyPlayer",1,0,"MediaBackend","Provided by app");
    QQmlApplicationEngine scene;
    scene.rootContext()->setContextProperty("app",&app);
    scene.rootContext()->setContextProperty("i18n",&app.i18n);
    scene.rootContext()->setContextProperty("library",&app.library);
    scene.rootContext()->setContextProperty("music",&app.music);
    scene.rootContext()->setContextProperty("youtubePlayer",&app.youtube);
    scene.rootContext()->setContextProperty("online",&app.online);
    scene.rootContext()->setContextProperty("catalogue",&app.catalogue);
    scene.rootContext()->setContextProperty("trayAvailable",false);
    scene.load(QUrl("qrc:/qml/Main.qml"));
    CHECK(!scene.rootObjects().isEmpty());
    auto window=qobject_cast<QQuickWindow*>(scene.rootObjects().first());CHECK(window);
    auto settle=[&] { QElapsedTimer timer;timer.start();while(timer.elapsed()<300){gui.processEvents();QCoreApplication::sendPostedEvents(nullptr,QEvent::DeferredDelete);QThread::msleep(5);} };
    {
      window->setProperty("page", "Downloads");
      settle();
      auto list = window->findChild<QQuickItem *>("downloadsList");
      CHECK(list);
      QTcpServer server;
      CHECK(server.listen(QHostAddress::LocalHost));
      const auto enqueue = [&](const QString &name) {
        const auto url = QString("http://127.0.0.1:%1/%2.wav").arg(server.serverPort()).arg(name);
        return app.online.enqueue({{"provider", "direct"}, {"id", name}, {"title", name}, {"webpage_url", url}},
                                  "Original", "", dir.filePath("live-downloads"));
      };
      const auto checkFirst = [&](const QString &id, const QString &state) {
        settle();
        QQuickItem *row = nullptr;
        CHECK(QMetaObject::invokeMethod(list, "itemAtIndex", Q_RETURN_ARG(QQuickItem *, row), Q_ARG(int, 0)));
        CHECK(row && row->property("record").toMap().value("id") == id);
        CHECK(row->property("record").toMap().value("state") == state);
        auto progress = row->findChild<QQuickItem *>("downloadProgress");
        CHECK(progress && progress->isVisible() && progress->height() > 0);
        if (state == "Completed") CHECK(progress->property("value").toInt() == 100);
      };
      const auto first = enqueue("first");
      checkFirst(first, "Active");
      auto slow = server.nextPendingConnection();
      CHECK(slow);
      const auto second = enqueue("second");
      checkFirst(second, "Active");
      auto fast = server.nextPendingConnection();
      CHECK(fast);
      auto finish = [&](QTcpSocket *socket, const QString &id) {
        QFile audio(dir.filePath("temporarily-away.wav"));
        CHECK(audio.open(QIODevice::ReadOnly));
        socket->write("HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\nContent-Length: " +
                      QByteArray::number(audio.size()) + "\r\nConnection: close\r\n\r\n" + audio.readAll());
        socket->disconnectFromHost();
        QElapsedTimer timer;
        timer.start();
        while (app.online.jobs().first().toMap().value("state") != "Completed" ||
               app.online.jobs().first().toMap().value("id") != id) {
          CHECK(timer.elapsed() < 10000);
          gui.processEvents();
          QThread::msleep(5);
        }
        checkFirst(id, "Completed");
      };
      finish(fast, second);
      finish(slow, first);
      Online restored(&store);
      CHECK(restored.jobs().first().toMap().value("id") == first);
      app.online.clearCompleted();
    }
    const auto liveUrl = qEnvironmentVariable("SILLYPLAYER_LIVE_PLAYBACK_URL");
    if (!liveUrl.isEmpty()) {
      window->setProperty("page", "Browse");
      for (int attempt = 0; attempt < 2; ++attempt) {
        QElapsedTimer elapsed;
        elapsed.start();
        app.online.resolve(liveUrl, true);
        while (app.youtube.position() <= 0 && elapsed.elapsed() < 65000) {
          gui.processEvents();
          QThread::msleep(5);
        }
        qInfo("Online playback attempt %d reached %.3f seconds after %lld ms", attempt + 1,
              app.youtube.position(), static_cast<long long>(elapsed.elapsed()));
        CHECK(app.youtube.position() > 0);
        while (app.online.details().value("artwork").toString().isEmpty() && elapsed.elapsed() < 65000) {
          gui.processEvents();
          QThread::msleep(5);
        }
        CHECK(!app.online.details().value("artwork").toString().isEmpty());
      }
      app.youtube.stop();
    }
    window->setProperty("page","Settings");settle();
    for(auto object:window->findChildren<QObject*>()) if(object->metaObject()->indexOfProperty("category")>=0 && object->metaObject()->indexOfProperty("categories")>=0) {
      if (qEnvironmentVariableIsSet("SILLYPLAYER_QA_DIR"))
        window->grabWindow().save(qEnvironmentVariable("SILLYPLAYER_QA_DIR")+"/appearance.png");
      auto help = window->findChild<QQuickItem*>("cropArtworkToggleHelp");
      CHECK(help);
      const auto crop = app.settings()["cropArtwork"];
      const auto point = help->mapToScene(help->boundingRect().center());
      auto mouse = [&](QEvent::Type type, QPointF pos) {
        const auto btn = type == QEvent::MouseMove ? Qt::NoButton : Qt::LeftButton;
        QMouseEvent event(type, pos, window->mapToGlobal(pos.toPoint()), btn,
                          type == QEvent::MouseButtonPress ? Qt::LeftButton : Qt::NoButton, Qt::NoModifier);
        QCoreApplication::sendEvent(window, &event);
        gui.processEvents();
      };
      mouse(QEvent::MouseMove, point);
      CHECK(help->property("showing").toBool() && !help->property("pinned").toBool());
      mouse(QEvent::MouseMove, {800, 600});
      CHECK(!help->property("showing").toBool());
      mouse(QEvent::MouseMove, point);
      mouse(QEvent::MouseButtonPress, point);
      mouse(QEvent::MouseButtonRelease, point);
      mouse(QEvent::MouseMove, {800, 600});
      settle();
      CHECK(help->property("pinned").toBool() && app.settings()["cropArtwork"] == crop);
      if (qEnvironmentVariableIsSet("SILLYPLAYER_QA_DIR"))
        window->grabWindow().save(qEnvironmentVariable("SILLYPLAYER_QA_DIR")+"/help.png");
      mouse(QEvent::MouseButtonPress, {800, 600});
      mouse(QEvent::MouseButtonRelease, {800, 600});
      CHECK(!help->property("showing").toBool() && !help->property("pinned").toBool());
      // pinning help then destroying its settings category must clear pinnedHelp so hover keeps working
      mouse(QEvent::MouseMove, point);
      mouse(QEvent::MouseButtonPress, point);
      mouse(QEvent::MouseButtonRelease, point);
      CHECK(help->property("pinned").toBool());
      object->setProperty("category","Playback"); settle();
      auto playbackHelp = window->findChild<QQuickItem*>("smartShuffleEnabledHelp");
      CHECK(playbackHelp);
      const auto playbackHelpPoint = playbackHelp->mapToScene(playbackHelp->boundingRect().center());
      mouse(QEvent::MouseMove, playbackHelpPoint);
      CHECK(playbackHelp->property("showing").toBool() && !playbackHelp->property("pinned").toBool());
      mouse(QEvent::MouseMove, {800, 600});
      CHECK(!playbackHelp->property("showing").toBool());
      const auto smart = app.settings()["smartShuffle"];
      app.setSetting("smartShuffle", true);
      app.setShuffleBlacklist(true, {"Fixture artist"});
      app.setShuffleBlacklist(false, {"a"});
      for (const auto name : {"songBlacklist", "artistBlacklist"}) {
        auto button = window->findChild<QObject*>(name);
        CHECK(button && QMetaObject::invokeMethod(button, "clicked")); settle();
        auto dialog = window->findChild<QObject*>("shuffleBlacklist");
        CHECK(dialog && dialog->property("visible").toBool());
        if (qEnvironmentVariableIsSet("SILLYPLAYER_QA_DIR"))
          window->grabWindow().save(qEnvironmentVariable("SILLYPLAYER_QA_DIR")+"/"+name+".png");
        const bool artist = dialog->property("artists").toBool();
        CHECK(QMetaObject::invokeMethod(dialog, "toggle", Q_ARG(QVariant, QVariant(artist ? "Another artist" : "b"))));
        CHECK(QMetaObject::invokeMethod(dialog, "accept"));
        CHECK(app.isTrackExcludedFromShuffle("a") && app.isArtistExcludedFromShuffle("Fixture artist"));
        CHECK(app.isTrackExcludedFromShuffle("b") && app.isArtistExcludedFromShuffle("Another artist") == artist);
      }
      app.clearShuffleExclusions();
      app.setSetting("smartShuffle", smart);
      auto duration = window->findChild<QObject*>("pauseFadeDuration");
      CHECK(duration && !duration->property("visible").toBool());
      const auto fadeMs = app.settings()["pauseFadeMs"];
      app.setSetting("pauseFadeEnabled", true);
      CHECK(duration->property("visible").toBool());
      app.setSetting("pauseFadeEnabled", false);
      CHECK(!duration->property("visible").toBool() && app.settings()["pauseFadeMs"] == fadeMs);
      settle();
      // aggressive mouse wheel and touchpad scrolls must never overshoot past top or bottom bounds
      {
        auto scrollView = window->findChild<QQuickItem*>("settingsScroll");
        CHECK(scrollView);
        auto flick = scrollView->property("contentItem").value<QQuickItem*>();
        CHECK(flick && flick->property("contentHeight").toDouble() > flick->height());
        const double maxY = flick->property("contentHeight").toDouble() - flick->height();
        const auto center = scrollView->mapToScene(scrollView->boundingRect().center());
        auto sendWheel = [&](QPoint pixel, QPoint angle) {
          QWheelEvent we(center, window->mapToGlobal(center.toPoint()), pixel, angle,
                         Qt::NoButton, Qt::NoModifier, Qt::NoScrollPhase, false);
          QCoreApplication::sendEvent(window, &we);
          gui.processEvents();
        };
        sendWheel({0, 0}, {0, -120});
        double singleStepY = 0;
        QElapsedTimer wt; wt.start();
        while (wt.elapsed() < 260) {
          gui.processEvents();
          const double y = flick->property("contentY").toDouble();
          CHECK(y >= -0.5 && y <= maxY + 0.5);
          singleStepY = std::max(singleStepY, y);
          QThread::msleep(5);
        }
        CHECK(singleStepY > 20.0);
        for (int i = 0; i < 16; ++i) { sendWheel({0, 0}, {0, -120}); QThread::msleep(8); }
        for (int i = 0; i < 6; ++i) { sendWheel({0, -120}, {0, -120}); QThread::msleep(8); }
        wt.restart();
        while (wt.elapsed() < 400) {
          gui.processEvents();
          const double y = flick->property("contentY").toDouble();
          CHECK(y >= -0.5 && y <= maxY + 0.5);
          QThread::msleep(5);
        }
        CHECK(flick->property("contentY").toDouble() >= maxY - 2.0);
        for (int i = 0; i < 16; ++i) { sendWheel({0, 0}, {0, 120}); QThread::msleep(8); }
        for (int i = 0; i < 6; ++i) { sendWheel({0, 120}, {0, 120}); QThread::msleep(8); }
        wt.restart();
        while (wt.elapsed() < 400) {
          gui.processEvents();
          const double y = flick->property("contentY").toDouble();
          CHECK(y >= -0.5 && y <= maxY + 0.5);
          QThread::msleep(5);
        }
        CHECK(flick->property("contentY").toDouble() <= 2.0);
      }
      if(qEnvironmentVariableIsSet("SILLYPLAYER_QA_DIR")) {
        window->grabWindow().save(qEnvironmentVariable("SILLYPLAYER_QA_DIR")+"/settings-playback-rpc.png");
        object->setProperty("category","Library and storage"); settle();
        window->grabWindow().save(qEnvironmentVariable("SILLYPLAYER_QA_DIR")+"/settings-library-reinstate.png");
      }
      object->setProperty("category","Keyboard shortcuts"); settle();
      object->setProperty("category","Backup and restore"); settle();
      object->setProperty("category","Phone sync"); settle();
      if (qEnvironmentVariableIsSet("SILLYPLAYER_QA_DIR"))
        window->grabWindow().save(qEnvironmentVariable("SILLYPLAYER_QA_DIR")+"/sync.png");
      object->setProperty("category","About");
      break;
    }
    settle();
    // about logo unlocks developer mode after 3 clicks, then toggles with 1 click
    {
      auto exportLog = window->findChild<QQuickItem*>("exportLogButton");
      CHECK(exportLog && exportLog->isVisible());
      auto logo = window->findChild<QQuickItem*>("aboutLogoTrigger");
      auto devCard = window->findChild<QQuickItem*>("developerToolsCard");
      CHECK(logo && devCard && !devCard->isVisible() && !app.settings()["developerMode"].toBool());
      auto tapLogo = [&] {
        const auto pt = logo->mapToScene(logo->boundingRect().center());
        for (const auto type : {QEvent::MouseButtonPress, QEvent::MouseButtonRelease}) {
          QMouseEvent ev(type, pt, window->mapToGlobal(pt.toPoint()), Qt::LeftButton,
                         type == QEvent::MouseButtonPress ? Qt::LeftButton : Qt::NoButton, Qt::NoModifier);
          QCoreApplication::sendEvent(window, &ev);
        }
        settle();
      };
      tapLogo(); CHECK(!app.settings()["developerMode"].toBool());
      tapLogo(); CHECK(!app.settings()["developerMode"].toBool());
      tapLogo(); CHECK(app.settings()["developerMode"].toBool() && app.settings()["developerModeUnlocked"].toBool() && devCard->isVisible());
      const auto diag = app.diagnostics();
      CHECK(!diag["version"].toString().isEmpty() && !diag["library"].toString().isEmpty());
      tapLogo(); CHECK(!app.settings()["developerMode"].toBool() && !devCard->isVisible());
      tapLogo(); CHECK(app.settings()["developerMode"].toBool() && devCard->isVisible());
      tapLogo(); CHECK(!app.settings()["developerMode"].toBool());
    }
    // security checks: locale import validation, font magic header guard, scrobbler URL hardening, AutoEQ traversal guard
    {
      const QString fakeFont = dir.path() + "/fake.ttf";
      QFile ff(fakeFont); CHECK(ff.open(QIODevice::WriteOnly)); ff.write("NOT A FONT FILE"); ff.close();
      CHECK(!app.fonts.importFontFile(fakeFont)["ok"].toBool());
      const QString goodLocale = dir.path() + "/pt-BR.json";
      QFile lf(goodLocale); CHECK(lf.open(QIODevice::WriteOnly)); lf.write(R"({"_meta":{"name":"Portuguese"},"nav.music":"Musica"})"); lf.close();
      const auto imported = app.i18n.importLocaleFile(goodLocale);
      CHECK(imported["ok"].toBool() && imported["code"].toString() == "pt-BR");
      const QString badLocale = dir.path() + "/bad.json";
      QFile bf(badLocale); CHECK(bf.open(QIODevice::WriteOnly)); bf.write("not json"); bf.close();
      CHECK(!app.i18n.importLocaleFile(badLocale)["ok"].toBool());
      CHECK(Scrobbler::normalizeBaseUrl("http://public.example.com") == "https://public.example.com");
      CHECK(Scrobbler::normalizeBaseUrl("http://192.168.1.25:42010/") == "http://192.168.1.25:42010");
      CHECK(Scrobbler::normalizeBaseUrl("http://user:pass@evil.example") == "https://api.listenbrainz.org");
      CHECK(AutoEq::parseIndex("- [Evil](../secret/path)\n- [Good](./oratory1990/over-ear/HD%20600)").size() == 1);
    }
    if(qEnvironmentVariableIsSet("SILLYPLAYER_QA_DIR")) window->grabWindow().save(qEnvironmentVariable("SILLYPLAYER_QA_DIR")+"/about-reliability.png");
    if(qEnvironmentVariableIsSet("SILLYPLAYER_QA_DIR")) window->grabWindow().save(qEnvironmentVariable("SILLYPLAYER_QA_DIR")+"/settings.png");
    window->setWidth(680);settle();
    if(qEnvironmentVariableIsSet("SILLYPLAYER_QA_DIR")) window->grabWindow().save(qEnvironmentVariable("SILLYPLAYER_QA_DIR")+"/settings-narrow.png");
    window->setWidth(1160);settle();
    window->setProperty("page","Music");
    const auto uiPlaylist=app.createCollection("Picker test","playlist");
    {
      const auto output = qEnvironmentVariable("SILLYPLAYER_QA_DIR");
      auto pane = window->findChild<QObject*>("musicPane");
      auto sort = window->findChild<QObject*>("songSort");
      auto searchField = window->findChild<QObject*>("musicTrackSearch");
      CHECK(pane && sort && searchField);
      settle();
      CHECK(sort->property("width").toInt() >= sort->property("implicitWidth").toInt());
      if (!output.isEmpty()) window->grabWindow().save(output + "/songs.png");
      pane->setProperty("tab", "Playlists"); settle();
      if (!output.isEmpty()) window->grabWindow().save(output + "/playlists.png");
      auto add = window->findChild<QObject*>("addCollection");
      auto newPlaylist = window->findChild<QObject*>("newPlaylistAction");
      auto nameDialog = window->findChild<QObject*>("collectionNameDialog");
      CHECK(add && newPlaylist && nameDialog && window->findChild<QObject*>("importPlaylistRow"));
      CHECK(QMetaObject::invokeMethod(add, "clicked")); settle();
      CHECK(pane->property("menuOpen").toBool());
      CHECK(QMetaObject::invokeMethod(newPlaylist, "triggered")); settle();
      CHECK(nameDialog->property("visible").toBool());
      CHECK(QMetaObject::invokeMethod(nameDialog, "reject"));
      pane->setProperty("tab", "Songs");
      window->setWidth(960);
      window->setProperty("page", "Split"); settle();
      CHECK(searchField->property("width").toInt() >= 140);
      if (!output.isEmpty()) window->grabWindow().save(output + "/split.png");
      window->setProperty("page", "Music");
      window->setWidth(1160);
    }
    CHECK(QMetaObject::invokeMethod(window,"addSongs",Q_ARG(QVariant,QVariant(uiPlaylist))));settle();
    auto picker=window->findChild<QObject*>("addSongsDialog");CHECK(picker && picker->property("visible").toBool());
    CHECK(QMetaObject::invokeMethod(picker,"toggle",Q_ARG(QVariant,QVariant(0)),Q_ARG(QVariant,QVariant(0))));
    CHECK(picker->property("selectedIds").value<QJSValue>().toVariant().toMap().size()==1);
    auto search=window->findChild<QObject*>("addSongSearch");CHECK(search);
    search->setProperty("text","no matching fixture");settle();
    CHECK(picker->property("selectedIds").value<QJSValue>().toVariant().toMap().size()==1);
    search->setProperty("text","");settle();
    if(qEnvironmentVariableIsSet("SILLYPLAYER_QA_DIR")) {settle();window->grabWindow().save(qEnvironmentVariable("SILLYPLAYER_QA_DIR")+"/song-picker.png");}
    CHECK(QMetaObject::invokeMethod(picker,"toggle",Q_ARG(QVariant,QVariant(1)),Q_ARG(QVariant,QVariant(int(Qt::ShiftModifier)))));
    CHECK(picker->property("selectedIds").value<QJSValue>().toVariant().toMap().size()==2);
    auto confirm=window->findChild<QObject*>("confirmAddSongs");CHECK(confirm);
    CHECK(QMetaObject::invokeMethod(confirm,"clicked"));
    CHECK(app.collectionTracks(uiPlaylist).size()==2);
    CHECK(picker->property("selectedIds").value<QJSValue>().toVariant().toMap().isEmpty());
    CHECK(QMetaObject::invokeMethod(picker,"reject"));
    CHECK(!picker->property("visible").toBool());
    {
      auto menu = window->findChild<QObject*>("songMenu");
      window->setProperty("selectedTrack", QVariantMap{{"id", "a"}, {"artist", "Artist"}, {"liked", true}});
      CHECK(menu && QMetaObject::invokeMethod(menu, "open")); settle();
      CHECK(menu->property("visible").toBool());
      if (qEnvironmentVariableIsSet("SILLYPLAYER_QA_DIR"))
        window->grabWindow().save(qEnvironmentVariable("SILLYPLAYER_QA_DIR")+"/song-menu.png");
      CHECK(QMetaObject::invokeMethod(menu, "close")); settle();
    }
    // bulk actions toolbar and deferred dialog unload checks
    {
      CHECK(store.exec("UPDATE tracks SET path=?, available=1 WHERE id='a'", {dir.path() + "/temporarily-away.wav"}));
      emit app.library.changed(); settle();
      auto musicPaneObj = window->findChild<QObject*>("musicPane");
      auto selectBtn = window->findChild<QObject*>("selectSongs");
      auto selectAllBtn = window->findChild<QObject*>("selectAllSongs");
      CHECK(musicPaneObj && selectBtn && selectAllBtn);
      CHECK(QMetaObject::invokeMethod(selectBtn, "clicked")); settle();
      CHECK(QMetaObject::invokeMethod(selectAllBtn, "clicked")); settle();
      CHECK(musicPaneObj->property("selectedCount").toInt() >= 2);
      if (qEnvironmentVariableIsSet("SILLYPLAYER_QA_DIR"))
        window->grabWindow().save(qEnvironmentVariable("SILLYPLAYER_QA_DIR")+"/selection.png");
      auto actions = window->findChild<QObject*>("selectionActions");
      CHECK(actions && actions->property("enabled").toBool());
      CHECK(QMetaObject::invokeMethod(actions, "clicked")); settle();
      CHECK(musicPaneObj->property("menuOpen").toBool());
      if (qEnvironmentVariableIsSet("SILLYPLAYER_QA_DIR"))
        window->grabWindow().save(qEnvironmentVariable("SILLYPLAYER_QA_DIR")+"/selection-menu.png");
      for (const auto &p : QList<QPair<const char*, const char*>>{
          {"bulkAddQueue", "list-end"}, {"bulkPlayNext", "list-start"}, {"bulkAddPlaylist", "list-plus"},
          {"bulkEditTags", "pencil"}, {"bulkCleanTitles", "sparkles"}, {"bulkTrash", "trash-2"},
          {"songAddPlaylist", "list-plus"}, {"songSpeedAction", "gauge"}, {"songEqualizerAction", "sliders-vertical"}}) {
        auto item = window->findChild<QObject*>(p.first);
        CHECK(item && item->property("glyph").toString() == p.second);
      }
      for (auto item : window->findChildren<QObject*>()) {
        if (item->metaObject()->indexOfProperty("labelKey") < 0) continue;
        CHECK(!item->property("text").toString().isEmpty());
        CHECK(QFile::exists(":/assets/icons/" + item->property("glyph").toString() + ".svg"));
      }
      for (const auto &p : QList<QPair<const char*, const char*>>{{"bulkAddPlaylist", "bulkPlaylistDialog"}, {"bulkEditTags", "bulkEditTagsDialog"}}) {
        CHECK(QMetaObject::invokeMethod(window->findChild<QObject*>(p.first), "triggered")); settle();
        auto dlg = window->findChild<QObject*>(p.second);
        CHECK(dlg && dlg->property("visible").toBool());
        CHECK(QMetaObject::invokeMethod(dlg, "close")); settle();
        CHECK(!dlg->property("visible").toBool());
      }
      CHECK(QMetaObject::invokeMethod(window->findChild<QObject*>("bulkAddQueue"), "triggered")); settle();
      const int queuedAfterAdd = app.queue().size();
      CHECK(queuedAfterAdd > 0);
      CHECK(QMetaObject::invokeMethod(window, "toggleQueue")); settle();
      if (qEnvironmentVariableIsSet("SILLYPLAYER_QA_DIR"))
        window->grabWindow().save(qEnvironmentVariable("SILLYPLAYER_QA_DIR")+"/queue.png");
      CHECK(QMetaObject::invokeMethod(window, "toggleQueue")); settle();
      CHECK(QMetaObject::invokeMethod(window->findChild<QObject*>("bulkPlayNext"), "triggered")); settle();
      CHECK(app.queue().size() > queuedAfterAdd && !musicPaneObj->property("resultMessage").toString().isEmpty());
      CHECK(QMetaObject::invokeMethod(musicPaneObj, "clearSelection")); settle();
      for (int cycle = 0; cycle < 3; ++cycle) {
        CHECK(QMetaObject::invokeMethod(window, "addSongs", Q_ARG(QVariant, QVariant(uiPlaylist)))); settle();
        auto dlg = window->findChild<QObject*>("addSongsDialog");
        CHECK(dlg && dlg->property("visible").toBool() && QMetaObject::invokeMethod(dlg, "reject")); settle();
      }
    }
    // narrow window volume popover: slider stays accessible when inline volume hides at <= 780px
    {
      const double initialVol = app.music.volume();
      app.music.setVolume(62); settle();
      window->setWidth(660); settle();
      auto volBtn = window->findChild<QObject*>("musicVolumeButton");
      auto volPopup = window->findChild<QObject*>("compactVolumePopup");
      CHECK(volBtn && volPopup && !volPopup->property("opened").toBool());
      CHECK(QMetaObject::invokeMethod(volBtn, "clicked")); settle();
      CHECK(volPopup->property("opened").toBool());
      auto compactSlider = window->findChild<QObject*>("compactMusicVolume");
      auto compactMute = window->findChild<QObject*>("compactVolumeMute");
      CHECK(compactSlider && compactMute);
      compactSlider->setProperty("value", 42);
      CHECK(QMetaObject::invokeMethod(compactSlider, "moved")); settle();
      CHECK(qRound(app.music.volume()) == 42);
      CHECK(QMetaObject::invokeMethod(compactMute, "clicked")); settle();
      CHECK(qRound(app.music.volume()) == 0);
      CHECK(QMetaObject::invokeMethod(compactMute, "clicked")); settle();
      CHECK(qRound(app.music.volume()) == 42);
      window->setWidth(1160); settle();
      CHECK(!volPopup->property("opened").toBool());
      app.music.setVolume(initialVol); settle();
    }
    // lazy url-loaded dialogs and panes open, close, and unload cleanly on demand
    {
      const QVariant firstTrack = app.library.tracks().first();
      window->setProperty("selectedTrack", firstTrack); settle();
      auto verifyDialog = [&](const char *method, const char *objName, const QVariant &arg = QVariant()) {
        if (arg.isValid()) CHECK(QMetaObject::invokeMethod(window, method, Q_ARG(QVariant, arg)));
        else CHECK(QMetaObject::invokeMethod(window, method));
        settle();
        auto dlg = window->findChild<QObject*>(objName);
        CHECK(dlg && dlg->property("visible").toBool());
        CHECK(QMetaObject::invokeMethod(dlg, "close")); settle();
        CHECK(!window->findChild<QObject*>(objName));
      };
      verifyDialog("openAddToPlaylist", "addToPlaylistDialog");
      verifyDialog("editSpeed", "speedDialog", firstTrack);
      verifyDialog("editVolume", "songVolumeDialog", firstTrack);
      verifyDialog("openEqualizer", "eqDialog");
      verifyDialog("editMetadata", "metadataDialog");
      verifyDialog("showInfo", "songInfoDialog");
      verifyDialog("download", "downloadDialog", QVariantMap{{"title", "Test Song"}, {"provider", "youtube"}, {"url", "https://example.com"}});
      for (const QString &targetPage : QStringList{"Downloads", "Me!", "Browse", "Settings", "Music"}) {
        CHECK(QMetaObject::invokeMethod(window, "navigate", Q_ARG(QVariant, QVariant(targetPage)))); settle();
      }
      window->setProperty("expanded", true); settle();
      CHECK(window->findChild<QObject*>("expandedVolume"));
      window->setProperty("expanded", false); settle();
      CHECK(!window->findChild<QObject*>("expandedVolume"));
    }
    const qint64 nowMs = QDateTime::currentMSecsSinceEpoch();
    const QString firstTrackId = app.library.tracks().first().toMap()["id"].toString();
    CHECK(store.exec("INSERT OR IGNORE INTO listening_plays(session,track,playedAt) VALUES('ins-1',?,?)", {firstTrackId, nowMs}));
    CHECK(store.exec("INSERT INTO track_listens(track,plays,lastPlayed) VALUES(?,1,?) ON CONFLICT(track) DO UPDATE SET plays=plays+1,lastPlayed=excluded.lastPlayed", {firstTrackId, nowMs}));
    const auto dayIns = app.listening.insights("day");
    CHECK(dayIns["totalPlays"].toLongLong() >= 1);
    CHECK(dayIns["buckets"].toList().size() == 6);
    CHECK(dayIns["streakDays"].toInt() >= 1);
    const auto weekIns = app.listening.insights("week");
    CHECK(weekIns["buckets"].toList().size() == 7);
    const auto monthIns = app.listening.insights("month");
    CHECK(monthIns["buckets"].toList().size() == 30);

    // generated albums must merge featuring artists into one album instead of duplicating
    CHECK(store.exec(
        "INSERT INTO tracks(id,path,title,artist,album,albumArtist,duration,available,deleted,added) VALUES"
        "('fa1','/tmp/fa/1.mp3','Track 1','ANGUISH','FALLEN ANGEL','',120,1,0,1000),"
        "('fa2','/tmp/fa/2.mp3','Track 2','ANGUISH, EXILED','FALLEN ANGEL','',130,1,0,1001),"
        "('fa3','/tmp/fa/3.mp3','Track 3','ANGUISH, Elfass','fallen angel','',140,1,0,1002)"));
    emit app.library.changed();
    int fallenCount = 0;
    QString fallenId;
    int fallenTracksCount = 0;
    for (const auto &v : app.collections()) {
      const auto m = v.toMap();
      if (m["kind"].toString() == "generated" && m["name"].toString().compare("FALLEN ANGEL", Qt::CaseInsensitive) == 0) {
        fallenCount++;
        fallenId = m["id"].toString();
        fallenTracksCount = m["count"].toInt();
      }
    }
    CHECK(fallenCount == 1);
    CHECK(fallenTracksCount == 3);
    CHECK(app.collectionTracks(fallenId).size() == 3);

    // pinning playlists and artists keeps them sorted first
    const auto pinA = app.createCollection("Alpha List", "playlist");
    const auto pinB = app.createCollection("Beta List", "playlist");
    CHECK(!app.isPinned("playlist", pinB));
    app.togglePin("playlist", pinB);
    CHECK(app.isPinned("playlist", pinB));
    QStringList playlistIds;
    for (const auto &v : app.collections()) {
      const auto m = v.toMap();
      if (m["kind"].toString() == "playlist") playlistIds << m["id"].toString();
    }
    CHECK(!playlistIds.isEmpty() && playlistIds.first() == pinB);
    app.deleteCollection(pinB);
    CHECK(!app.isPinned("playlist", pinB));

    app.togglePin("artist", "artist:elfass");
    CHECK(app.isPinned("artist", "artist:elfass"));
    QStringList artistIds;
    for (const auto &v : app.collections()) {
      const auto m = v.toMap();
      if (m["kind"].toString() == "artist") artistIds << m["id"].toString();
    }
    CHECK(!artistIds.isEmpty() && artistIds.first() == "artist:elfass");

    // crossfade and smart shuffle settings defaults and updates
    CHECK(app.settings()["crossfadeMs"].toInt() == 0);
    CHECK(app.settings()["smartShuffle"].toBool() == false);
    app.setSetting("crossfadeMs", 3000);
    CHECK(app.music.crossfadeMs() == 3000);
    app.setSetting("smartShuffle", true);
    CHECK(app.settings()["smartShuffle"].toBool() == true);

    // smart shuffle avoids back to back same artist when other artists are available
    {
      QVector<SmartShuffleItem> items;
      for (int i = 0; i < 4; ++i) items << SmartShuffleItem{i, "Artist A", 0};
      for (int i = 4; i < 8; ++i) items << SmartShuffleItem{i, "Artist B", 0};
      for (int i = 8; i < 12; ++i) items << SmartShuffleItem{i, "Artist C", 0};
      std::mt19937 rng(42);
      const auto order = smartShuffleOrder(items, "Artist A", rng, 1'000'000'000LL);
      CHECK(order.size() == 12);
      CHECK(items[order.first()].artist != "Artist A");
      int consecutiveSame = 0;
      for (int i = 1; i < order.size(); ++i) {
        if (items[order[i]].artist == items[order[i - 1]].artist) consecutiveSame++;
      }
      CHECK(consecutiveSame == 0);
    }

    // folder tree view builds nested roots, breadcrumbs, direct tracks, and counts
    {
      QVariantList fakeTracks{
        QVariantMap{{"id", "1"}, {"title", "Root Song"}, {"path", "/music/root.mp3"}, {"art", ""}},
        QVariantMap{{"id", "2"}, {"title", "Rock Song"}, {"path", "/music/Rock/Classic/song.mp3"}, {"art", ""}},
        QVariantMap{{"id", "3"}, {"title", "Alt Song"}, {"path", "/music/Rock/alt.mp3"}, {"art", ""}},
      };
      QVariantList fakeRoots{QVariantMap{{"id", "r1"}, {"path", "/music"}}};
      const auto rootView = buildFolderView(fakeTracks, fakeRoots, "/music", "");
      CHECK(rootView["folders"].toList().size() == 1);
      CHECK(rootView["folders"].toList().first().toMap()["trackCount"].toInt() == 3);
      CHECK(rootView["folders"].toList().first().toMap()["subfolderCount"].toInt() == 1);
      const auto musicView = buildFolderView(fakeTracks, fakeRoots, "/music", "/music");
      CHECK(musicView["tracks"].toList().size() == 1);
      CHECK(musicView["folders"].toList().size() == 1);
      CHECK(musicView["folders"].toList().first().toMap()["name"].toString() == "Rock");
      CHECK(musicView["folders"].toList().first().toMap()["trackCount"].toInt() == 2);
      const auto classicView = buildFolderView(fakeTracks, fakeRoots, "/music", "/music/Rock/Classic");
      CHECK(classicView["tracks"].toList().size() == 1);
      CHECK(classicView["parentPath"].toString() == "/music/Rock");
      CHECK(classicView["breadcrumbs"].toList().size() == 4);
    }

    // toggling sort direction on desktop Songs stays at the top of the list
    auto musicPane = window->findChild<QObject*>("musicPane");
    auto songList = window->findChild<QObject*>("musicSongList");
    auto sortDirBtn = window->findChild<QObject*>("songSortDirection");
    CHECK(musicPane && songList && sortDirBtn);
    const bool initialAsc = musicPane->property("songSortAsc").toBool();
    auto directionItem = qobject_cast<QQuickItem *>(sortDirBtn);
    CHECK(directionItem && directionItem->height() < directionItem->parentItem()->height());
    const auto arrowSize = directionItem->size();
    CHECK(QMetaObject::invokeMethod(sortDirBtn, "clicked"));
    settle();
    CHECK(musicPane->property("songSortAsc").toBool() == !initialAsc && directionItem->size() == arrowSize);
    CHECK(songList->property("contentY").toDouble() <= 1.0);

    // allowPlaylistDuplicates defaults off, preserves existing duplicates, skips on auto add, and removes duplicates cleanly
    CHECK(app.settings()["allowPlaylistDuplicates"].toBool() == false);
    const auto dupPl = app.createCollection("Dup Cleanup", "playlist");
    CHECK(app.addTracksToCollection(dupPl, {"fa1", "fa1", "fa2", "fa1"}, "duplicates")["added"].toInt() == 4);
    CHECK(app.countPlaylistDuplicates(dupPl) == 2);
    const auto skipAuto = app.addTracksToCollection(dupPl, {"fa1", "fa3"}, "auto");
    CHECK(skipAuto["added"].toInt() == 1 && skipAuto["skipped"].toInt() == 1);
    CHECK(app.countPlaylistDuplicates(dupPl) == 2);
    const auto cleaned = app.removePlaylistDuplicates(dupPl);
    CHECK(cleaned["status"] == "done" && cleaned["removed"].toInt() == 2);
    CHECK(app.countPlaylistDuplicates(dupPl) == 0);
    const auto dupTracksAfter = app.collectionTracks(dupPl);
    CHECK(dupTracksAfter.size() == 3);
    CHECK(dupTracksAfter[0].toMap()["id"] == "fa1");
    CHECK(dupTracksAfter[1].toMap()["id"] == "fa2");
    CHECK(dupTracksAfter[2].toMap()["id"] == "fa3");
    app.setSetting("allowPlaylistDuplicates", true);
    const auto allowAuto = app.addTracksToCollection(dupPl, {"fa2"}, "auto");
    CHECK(allowAuto["added"].toInt() == 1 && allowAuto["skipped"].toInt() == 0);
    app.setSetting("allowPlaylistDuplicates", false);

    // playlist sorting inside opened collection reverses playlist order and restores on reopen
    musicPane->setProperty("collectionId", dupPl);
    settle();
    auto colSort = window->findChild<QObject*>("collectionSort");
    auto colSortDir = window->findChild<QObject*>("collectionSortDirection");
    CHECK(colSort && colSortDir);
    CHECK(QMetaObject::invokeMethod(colSortDir, "clicked"));
    settle();
    CHECK(musicPane->property("collectionSortAsc").toBool() == false);
    musicPane->setProperty("collectionId", "");
    settle();

    // custom eq presets validation, persistence, tombstone deletion, and sync merge
    CHECK(app.saveEqPreset("Flat", {1,2,3,4,5,6,7,8,9,10})["ok"].toBool() == false);
    const auto savedPreset = app.saveEqPreset("Breakcore Punch", {6,4,2,0,-1,0,2,4,5,6});
    CHECK(savedPreset["ok"].toBool() == true);
    CHECK(app.settings()["eqPreset"].toString() == "Breakcore Punch");
    CHECK(app.settings()["eqCustomPresets"].toList().size() == 1);
    const QString presetId = savedPreset["preset"].toMap()["id"].toString();
    const auto mergedRemote = SyncManager::mergeEqPresets(
      store.setting("eqCustomPresets").toList(),
      QVariantList{QVariantMap{{"id","remote-1"},{"name","Late Night"},{"gains",QVariantList{3,2,1,0,0,-1,-2,0,1,2}},{"updatedAt",9999999999999LL},{"deleted",false}}});
    store.setSetting("eqCustomPresets", mergedRemote);
    CHECK(SyncManager::mergeEqPresets(mergedRemote, QVariantList{QVariantMap{{"id",presetId},{"name","Breakcore Punch"},{"gains",QVariantList{}},{"updatedAt",9999999999999LL},{"deleted",true}}})
      .size() == 2);
    CHECK(app.deleteEqPreset("Breakcore Punch")["ok"].toBool() == true);

    // youtube music playlist link canonicalization with tracking params
    CHECK(YouTubePlaylist::canonicalUrl("https://music.youtube.com/playlist?list=PLWyngZ1wSkETpYiqDXHs7N1kUkuXj_VIK&drli=1")
      == "https://www.youtube.com/playlist?list=PLWyngZ1wSkETpYiqDXHs7N1kUkuXj_VIK");
    CHECK(YouTubePlaylist::canonicalUrl("https://music.youtube.com/playlist/?list=PLWyngZ1wSkETpYiqDXHs7N1kUkuXj_VIK&drli=1")
      == "https://www.youtube.com/playlist?list=PLWyngZ1wSkETpYiqDXHs7N1kUkuXj_VIK");

    // desktop effective volume scales past 100% up to 300% off the 0-100 main slider
    app.music.setVolume(80);
    app.music.setTrackVolume(200);
    CHECK(std::abs(app.music.effectiveVolume() - 160.0) < 0.01);
    app.music.setVolume(100);
    app.music.setTrackVolume(300);
    CHECK(std::abs(app.music.effectiveVolume() - 300.0) < 0.01);
    app.music.setTrackVolume(100);

    // deleted tracks must not count as duplicates or trigger collectionContains
    const auto delPl = app.createCollection("Deleted Check", "playlist");
    CHECK(app.addTracksToCollection(delPl, {"fa1", "fa1"}, "duplicates")["added"].toInt() == 2);
    CHECK(app.collectionContains(delPl, "fa1") == true);
    CHECK(app.countPlaylistDuplicates(delPl) == 1);
    CHECK(store.exec("UPDATE tracks SET deleted=1 WHERE id='fa1'"));
    CHECK(app.collectionContains(delPl, "fa1") == false);
    CHECK(app.countPlaylistDuplicates(delPl) == 0);
    CHECK(store.exec("UPDATE tracks SET deleted=0 WHERE id='fa1'"));

    // clock-skewed eq preset edits/deletes still win locally and full eq state merges cleanly
    store.setSetting("eqCustomPresets", QVariantList{
      QVariantMap{{"id","skew-1"},{"name","Skewed"},{"gains",QVariantList{1,0,0,0,0,0,0,0,0,0}},{"updatedAt",9999999999990LL},{"deleted",false}}
    });
    const auto skewSave = app.saveEqPreset("Skewed", {5,4,3,2,1,0,0,0,0,0});
    CHECK(skewSave["ok"].toBool() == true);
    CHECK(skewSave["preset"].toMap()["updatedAt"].toLongLong() > 9999999999990LL);
    CHECK(app.deleteEqPreset("Skewed")["ok"].toBool() == true);
    bool skewedDeleted = false;
    for (const auto &v : store.setting("eqCustomPresets").toList()) {
      const auto m = v.toMap();
      if (m["id"] == "skew-1") skewedDeleted = m["deleted"].toBool();
    }
    CHECK(skewedDeleted);

    const auto eqStateMerged = SyncManager::mergeEqState(
      {{"enabled", false}, {"preset", "Flat"}, {"gains", QVariantList{0,0,0,0,0,0,0,0,0,0}}, {"updatedAt", 100}},
      {{"enabled", true}, {"preset", "Late Night"}, {"gains", QVariantList{3,2,1,0,0,-1,-2,0,1,2}}, {"updatedAt", 200}},
      QVariantList{QVariantMap{{"id","r1"},{"name","Late Night"},{"gains",QVariantList{4,3,2,0,0,0,0,0,0,0}},{"updatedAt",250},{"deleted",false}}});
    CHECK(eqStateMerged["enabled"].toBool() == true);
    CHECK(eqStateMerged["preset"].toString() == "Late Night");
    CHECK(eqStateMerged["gains"].toList().first().toDouble() == 4.0);
    const auto eqStateAfterDel = SyncManager::mergeEqState(
      eqStateMerged, {},
      QVariantList{QVariantMap{{"id","r1"},{"name","Late Night"},{"gains",QVariantList{}},{"updatedAt",300},{"deleted",true}}});
    CHECK(eqStateAfterDel["preset"].toString() == "Custom");

    // stream quality preview formatting for download dialog
    const auto qLabel = app.online.streamQualityLabel({
      {"provider", "youtube"},
      {"requested_formats", QVariantList{QVariantMap{{"acodec", "opus"}, {"abr", 128.4}, {"ext", "webm"}, {"filesize", 3500000}}}},
    });
    CHECK(qLabel.contains("128 kbps") && qLabel.contains("WEBM") && qLabel.contains("OPUS"));

    // portable sqlite mirror saves into musicDir and recovers cleanly into an empty store
    const QString mirrorDir = dir.path() + "/mirror-music";
    app.setSetting("musicDir", mirrorDir);
    const auto mirrorRes = app.recovery.saveNow(false);
    CHECK(mirrorRes["ok"].toBool() == true);
    CHECK(QFileInfo::exists(mirrorDir + "/.sillyplayer-library-0.sqlite3"));
    {
      Store fresh(dir.path() + "/fresh-recovery.sqlite3");
      DesktopRecovery freshRec(&fresh);
      const auto recRes = freshRec.recoverFromFolder(mirrorDir);
      CHECK(recRes["ok"].toBool() == true);
      CHECK(recRes["restored"].toInt() > 0);
      CHECK(fresh.setting("eqPreset").toString() == app.settings()["eqPreset"].toString());
    }

    // developer mode and maintenance mode gate desktop library reset
    CHECK(app.resetDesktopLibrary(false)["ok"].toBool() == false);
    app.setSetting("developerMode", true);
    CHECK(app.resetDesktopLibrary(false)["ok"].toBool() == false); // blocked while in maintenance
    app.library.endMaintenance();
    {
      QElapsedTimer waitScan; waitScan.start();
      while (app.library.scanning() && waitScan.elapsed() < 10000) { gui.processEvents(); QThread::msleep(5); }
      CHECK(!app.library.scanning());
    }

    // discord rpc cover lookup (iTunes -> Deezer -> optional upload) caches in rpc_covers and mirrors to folder db
    {
      QTcpServer coverServer; CHECK(coverServer.listen(QHostAddress::LocalHost));
      QObject::connect(&coverServer, &QTcpServer::newConnection, [&] {
        while (coverServer.hasPendingConnections()) {
          auto *sock = coverServer.nextPendingConnection();
          QObject::connect(sock, &QTcpSocket::readyRead, sock, [sock] {
            const QByteArray req = sock->readAll();
            QByteArray body;
            if (req.contains("/itunes") && req.contains("Alpha")) {
              body = R"({"results":[{"trackName":"Alpha Song","artistName":"Alpha Artist","artworkUrl100":"https://is1-ssl.mzstatic.com/a/100x100bb.jpg"}]})";
            } else if (req.contains("/deezer") && req.contains("Beta")) {
              body = R"({"data":[{"title":"Beta Song","artist":{"name":"Beta Artist"},"album":{"cover_big":"https://cdn.example.test/beta-500.jpg"}}]})";
            } else if (req.contains("/upload")) {
              body = "https://litter.catbox.moe/testcover.jpg";
            } else {
              body = R"({"results":[],"data":[]})";
            }
            sock->write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " +
                        QByteArray::number(body.size()) + "\r\nConnection: close\r\n\r\n" + body);
            sock->disconnectFromHost();
          });
          QObject::connect(sock, &QTcpSocket::disconnected, sock, &QObject::deleteLater);
        }
      });
      const QString base = QString("http://127.0.0.1:%1").arg(coverServer.serverPort());
      app.discord.setCoverEndpointsForTesting(base + "/itunes", base + "/deezer", base + "/upload");
      app.setSetting("discordRpcLookupCovers", true);
      app.setSetting("discordRpcUploadCovers", true);

      auto waitCover = [&](const QVariantMap &t) {
        QString resolved;
        auto conn = QObject::connect(&app.discord, &DiscordRpc::coverResolved,
                                     [&](const QString &id, const QString &url) { if (id == t["id"].toString()) resolved = url; });
        app.discord.resolveCoverNow(t);
        QElapsedTimer wt; wt.start();
        while (resolved.isEmpty() && wt.elapsed() < 5000) { gui.processEvents(); QThread::msleep(5); }
        QObject::disconnect(conn);
        return resolved;
      };
      CHECK(waitCover({{"id", "fa1"}, {"title", "Alpha Song"}, {"artist", "Alpha Artist"}})
            == "https://is1-ssl.mzstatic.com/a/600x600bb.jpg");
      CHECK(app.discord.cachedCoverUrl("fa1") == "https://is1-ssl.mzstatic.com/a/600x600bb.jpg");
      CHECK(waitCover({{"id", "fa2"}, {"title", "Beta Song"}, {"artist", "Beta Artist"}})
            == "https://cdn.example.test/beta-500.jpg");
      CHECK(waitCover({{"id", "fa3"}, {"title", "Unlisted Song"}, {"artist", "Obscure"}, {"art", QUrl::fromLocalFile(file).toString()}})
            == "https://litter.catbox.moe/testcover.jpg");

      // verify rpc_covers survives portable sqlite mirror save & recovery
      CHECK(app.recovery.saveNow(false)["ok"].toBool() == true);
      Store freshRpc(dir.path() + "/fresh-rpc.sqlite3");
      DesktopRecovery freshRpcRec(&freshRpc);
      CHECK(freshRpcRec.recoverFromFolder(mirrorDir)["ok"].toBool() == true);
      CHECK(freshRpc.rows("SELECT url FROM rpc_covers WHERE track='fa1'").first().toMap()["url"].toString()
            == "https://is1-ssl.mzstatic.com/a/600x600bb.jpg");
    }

    // reinstateFolder imports missing songs, restores deleted ones, extracts youtube links from filename/tags, and saves folder db
    {
      const QString reinstateDir = dir.path() + "/reinstate-folder";
      CHECK(QDir().mkpath(reinstateDir));
      const QString f1 = reinstateDir + "/Legacy Song [dQw4w9WgXcQ] abcd1234.mp3";
      const QString f2 = reinstateDir + "/Tagged Song.mp3";
      QProcess ff1;
      ff1.start("ffmpeg", {"-v", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=0.2",
                           "-metadata", "title=Legacy Song", "-metadata", "artist=Old Artist", f1});
      CHECK(ff1.waitForFinished(10000) && ff1.exitCode() == 0);
      QProcess ff2;
      ff2.start("ffmpeg", {"-v", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=520:duration=0.2",
                           "-metadata", "title=Tagged Song", "-metadata", "artist=Tag Artist",
                           "-metadata", QString::fromUtf8("comment=https://www.youtube.com/watch?v=9bZkp7q19f0 · Uploader: PSY · Original title: Gangnam Style"), f2});
      CHECK(ff2.waitForFinished(10000) && ff2.exitCode() == 0);

      const auto r1 = app.reinstateFolder(reinstateDir);
      CHECK(r1["ok"].toBool() == true);
      CHECK(r1["checked"].toInt() == 2);
      CHECK(r1["reinstated"].toInt() == 2);
      CHECK(r1["linksRestored"].toInt() == 2);
      CHECK(r1["dbSaved"].toBool() == true);
      const auto t1 = store.rows("SELECT id,videoId,sourceUrl FROM tracks WHERE path=?", {f1}).first().toMap();
      CHECK(t1["videoId"].toString() == "dQw4w9WgXcQ");
      const auto t2 = store.rows("SELECT id,videoId,sourceUrl,uploader FROM tracks WHERE path=?", {f2}).first().toMap();
      CHECK(t2["videoId"].toString() == "9bZkp7q19f0");
      CHECK(t2["uploader"].toString() == "PSY");

      // soft-deleted song in folder gets reinstated cleanly on re-check
      CHECK(store.exec("UPDATE tracks SET deleted=1,videoId='',sourceUrl='' WHERE id=?", {t1["id"]}));
      const auto r2 = app.reinstateFolder(reinstateDir);
      CHECK(r2["ok"].toBool() == true);
      CHECK(r2["reinstated"].toInt() == 1);
      CHECK(r2["linksRestored"].toInt() == 1);
      CHECK(store.rows("SELECT deleted,videoId FROM tracks WHERE id=?", {t1["id"]}).first().toMap()["deleted"].toInt() == 0);
      CHECK(store.rows("SELECT videoId FROM tracks WHERE id=?", {t1["id"]}).first().toMap()["videoId"].toString() == "dQw4w9WgXcQ");
    }

    // Pass 1 performance invariants: SQLite pragmas/indexes, table-scoped serials, 1-query allSettings, split Player positionChanged signal
    {
      CHECK(store.rows("PRAGMA synchronous").first().toMap().values().first().toInt() == 1);
      CHECK(store.rows("PRAGMA journal_mode").first().toMap().values().first().toString().toLower() == "wal");
      QSet<QString> indexNames;
      for (const auto &row : store.rows("SELECT name FROM sqlite_master WHERE type='index'"))
        indexNames.insert(row.toMap()["name"].toString());
      for (const QString &expected : {QStringLiteral("idx_members_col_track"), QStringLiteral("idx_members_track"),
                                      QStringLiteral("idx_track_roots_root"), QStringLiteral("idx_tracks_identity"),
                                      QStringLiteral("idx_tracks_videoId"), QStringLiteral("idx_track_listens_recent"),
                                      QStringLiteral("idx_sync_conflicts_ek"), QStringLiteral("idx_playlist_dl_path"),
                                      QStringLiteral("idx_playlist_dl_job")})
        CHECK(indexNames.contains(expected));

      const quint64 t0 = store.tracksSerial(), r0 = store.rootsSerial(), s0 = store.settingsSerial();
      store.setSetting("position", 42.5);
      store.setSetting("queueIndex", 1);
      store.setSetting("listeningSession", QVariantMap{{"track", "x"}});
      CHECK(store.tracksSerial() == t0);
      CHECK(store.rootsSerial() == r0);
      CHECK(store.settingsSerial() == s0);

      store.setSetting("palette", "Nord");
      CHECK(store.settingsSerial() > s0);
      CHECK(store.tracksSerial() == t0);
      CHECK(store.rootsSerial() == r0);
      const auto all = store.allSettings();
      CHECK(all.value("palette").toString() == "Nord");
      CHECK(all.value("position").toDouble() == 42.5);

      const QMetaObject *pmo = &Player::staticMetaObject;
      const int posPropIdx = pmo->indexOfProperty("position");
      CHECK(posPropIdx >= 0);
      CHECK(QByteArray(pmo->property(posPropIdx).notifySignal().name()) == "positionChanged");
      const int posSecPropIdx = pmo->indexOfProperty("positionSeconds");
      CHECK(posSecPropIdx >= 0);
      CHECK(QByteArray(pmo->property(posSecPropIdx).notifySignal().name()) == "positionSecondChanged");

      // flat and sparse eq graphs skip 0 db bands so libavfilter is bypassed when idle
      {
        Player eqProbe;
        eqProbe.setDsp(true, 0, 0, 0, true);
        CHECK(eqProbe.activeEqFilter().contains("channel_layouts=mono,aformat=channel_layouts=stereo"));
        eqProbe.setDsp(true, 0, 0, 0, false);
        CHECK(eqProbe.activeEqFilter().isEmpty());
        eqProbe.setEq(true, QVariantList{0, 0, 0, 0, 0, 0, 0, 0, 0, 0});
        CHECK(eqProbe.activeEqFilter().isEmpty());
        eqProbe.setEq(true, QVariantList{4.0, 0, 0, 0, 0, 0, 0, 0, 0, 0});
        CHECK(eqProbe.activeEqFilter().contains("volume=-4dB"));
        CHECK(eqProbe.activeEqFilter().count("equalizer=") == 1);
        eqProbe.setEq(true, QVariantList{-3.0, 0, 0, 0, 0, 0, 0, 0, 0, 0});
        CHECK(!eqProbe.activeEqFilter().contains("volume="));
        CHECK(eqProbe.activeEqFilter().count("equalizer=") == 1);
        eqProbe.setEq(false, QVariantList{4.0, 0, 0, 0, 0, 0, 0, 0, 0, 0});
        CHECK(eqProbe.activeEqFilter().isEmpty());
      }

      // Pass 2 checks: O(N log N) smartShuffleOrder, batched setSettings, trackCount, and cached Online::history
      {
        QVector<SmartShuffleItem> bigPool;
        bigPool.reserve(1500);
        const qint64 now = 1'700'000'000'000LL;
        for (int i = 0; i < 1500; ++i)
          bigPool.append({i, QString("Artist %1").arg(i % 30), now - qint64(i % 10) * 86400000LL});
        std::mt19937 rng(42);
        const auto order = smartShuffleOrder(bigPool, "Artist 0", rng, now);
        CHECK(order.size() == 1500);
        QSet<int> uniq(order.begin(), order.end());
        CHECK(uniq.size() == 1500);
        CHECK(bigPool[order.first()].artist != "Artist 0");
        for (int i = 1; i < order.size(); ++i)
          CHECK(bigPool[order[i]].artist != bigPool[order[i - 1]].artist);

        // single-artist edge case completes cleanly and returns exact permutation
        QVector<SmartShuffleItem> mono;
        for (int i = 0; i < 200; ++i) mono.append({i, "Same Artist", now});
        const auto monoOrder = smartShuffleOrder(mono, "Same Artist", rng, now);
        CHECK(monoOrder.size() == 200);
        CHECK(QSet<int>(monoOrder.begin(), monoOrder.end()).size() == 200);
      }

      int settingsSignals = 0;
      auto sconn = QObject::connect(&app, &App::settingsChanged, [&] { ++settingsSignals; });
      app.setSettings({{"windowWidth", 1280}, {"windowHeight", 720}, {"lastPage", "Music"}});
      QObject::disconnect(sconn);
      CHECK(settingsSignals == 1);
      CHECK(app.settings()["windowWidth"].toInt() == 1280);
      CHECK(app.settings()["windowHeight"].toInt() == 720);
      CHECK(app.library.trackCount() == app.library.tracks().size());

      store.exec("INSERT OR REPLACE INTO searches VALUES('youtube','synthwave',100)");
      app.online.removeHistory("nonexistent");
      CHECK(app.online.history().size() == 1);
      app.online.clearHistory();
      CHECK(app.online.history().isEmpty());

      // Pass 3 checks: Store::lastAffected, single-pass Listening::insights, and FolderTree root dedupe
      {
        CHECK(store.exec("INSERT OR REPLACE INTO tracks(id,path,title,artist,deleted) VALUES('p3a','/tmp/p3/a.mp3','P3A','Artist P3',0)"));
        const qint64 nowMs = QDateTime::currentMSecsSinceEpoch();
        CHECK(store.exec("INSERT OR REPLACE INTO listening_plays(session,track,playedAt) VALUES('s3-1','p3a',?),('s3-2','p3a',?)",
                         {nowMs, nowMs - 86400000LL}));
        CHECK(store.lastAffected() == 2);
        const auto ins = app.listening.insights("week");
        CHECK(ins["activeDays"].toInt() >= 2);
        CHECK(ins["streakDays"].toInt() >= 2);
        CHECK(store.exec("DELETE FROM listening_plays WHERE session IN ('s3-1','s3-2')"));
        CHECK(store.lastAffected() == 2);
        CHECK(store.exec("DELETE FROM tracks WHERE id='p3a'"));
      }
      {
        // cropArtwork default, rounded 16:9 square crop without upscaling, liked/recent cover inheritance, and playlist sort metadata
        CHECK(app.settings()["cropArtwork"].toBool() == true);
        const QString widePath = dir.path() + "/wide-cover.png";
        QImage wide(320, 180, QImage::Format_ARGB32);
        wide.fill(QColor(220, 40, 80));
        CHECK(wide.save(widePath));
        RoundedArtProvider provider;
        QSize outSz;
        const QImage cropped = provider.requestImage("1/0.25/" + QUrl::toPercentEncoding(QUrl::fromLocalFile(widePath).toString()), &outSz, QSize(128, 128));
        CHECK(!cropped.isNull() && cropped.width() == 128 && cropped.height() == 128);
        CHECK(qAlpha(cropped.pixel(0, 0)) == 0);
        CHECK(qAlpha(cropped.pixel(64, 64)) == 255);
        const QImage uncropped = provider.requestImage("0/0.25/" + QUrl::toPercentEncoding(QUrl::fromLocalFile(widePath).toString()), &outSz, QSize(128, 128));
        CHECK(!uncropped.isNull() && uncropped.width() == 128 && uncropped.height() == 72);

        const QString wideUrl = QUrl::fromLocalFile(widePath).toString();
        CHECK(store.exec("INSERT INTO tracks(id,path,title,artist,art,duration,available,deleted,added) VALUES('cov1','/tmp/cov1.mp3','Cover Song','Art',?,180,1,0,5000)", {wideUrl}));
        CHECK(store.exec("INSERT OR REPLACE INTO likes(track) VALUES('cov1')"));
        CHECK(store.exec("INSERT OR REPLACE INTO track_listens(track,plays,lastPlayed) VALUES('cov1',1,9999999999)"));
        CHECK(app.library.likedCover() == wideUrl);
        CHECK(app.recentCover() == wideUrl);
        const auto plSortId = app.createCollection("Sort Meta Pl", "playlist");
        CHECK(app.addTracksToCollection(plSortId, {"cov1"}, "skip")["added"].toInt() == 1);
        bool foundMeta = false;
        for (const auto &v : app.collections()) {
          const auto m = v.toMap();
          if (m["id"].toString() == plSortId) {
            foundMeta = (m["totalDuration"].toDouble() >= 180.0 && m["latestAdded"].toLongLong() == 5000 && m["sortOrder"].toLongLong() > 0);
          }
        }
        CHECK(foundMeta);
        app.deleteCollection(plSortId);
        CHECK(store.exec("DELETE FROM likes WHERE track='cov1'"));
        CHECK(store.exec("DELETE FROM track_listens WHERE track='cov1'"));
        CHECK(store.exec("DELETE FROM tracks WHERE id='cov1'"));
      }
      {
        // GlobalHotkeys parsing, validation, deduplication, and settings persistence
        Qt::KeyboardModifiers mods = Qt::NoModifier;
        int key = 0;
        QString canon;
        CHECK(GlobalHotkeys::parseShortcut("ctrl+alt+space", &mods, &key, &canon));
        CHECK(mods == (Qt::ControlModifier | Qt::AltModifier));
        CHECK(key == Qt::Key_Space);
        CHECK(canon == "Ctrl+Alt+Space");
        CHECK(!GlobalHotkeys::parseShortcut("A", &mods, &key, &canon)); // bare typing key rejected
        CHECK(!GlobalHotkeys::parseShortcut("Shift+A", &mods, &key, &canon));
        CHECK(GlobalHotkeys::parseShortcut("F9", &mods, &key, &canon));
        CHECK(canon == "F9");
        CHECK(app.hotkeys.formatKeyEvent(Qt::Key_Right, int(Qt::ControlModifier | Qt::AltModifier)) == "Ctrl+Alt+Right");
        CHECK(app.hotkeys.formatKeyEvent(Qt::Key_Control, int(Qt::ControlModifier)).isEmpty());

        app.hotkeys.setBinding("stop", "Ctrl+Alt+Right");
        // moving Ctrl+Alt+Right to stop must clear it from next
        CHECK(app.settings()["globalHotkeys"].toMap()["stop"].toString() == "Ctrl+Alt+Right");
        CHECK(app.settings()["globalHotkeys"].toMap()["next"].toString().isEmpty());
        app.hotkeys.resetDefaults();
        CHECK(app.settings()["globalHotkeys"].toMap()["next"].toString() == "Ctrl+Alt+Right");
        CHECK(app.settings()["globalHotkeys"].toMap()["stop"].toString().isEmpty());

        // I18n resolution, interpolation, live custom locale preview, and settings persistence
        CHECK(I18n::resolveCode("pt_BR", "en-US", {"en", "pt-BR"}) == "pt-BR");
        CHECK(I18n::resolveCode("system", "pt-BR", {"en", "pt"}) == "pt");
        CHECK(I18n::resolveCode("ja", "ja-JP", {"en"}) == "en");
        CHECK(I18n::interpolate("Hello {name}", {{"name", "Silly"}}) == "Hello Silly");
        CHECK(app.i18n.t("settings.title") == "Settings");
        const QString localesDir = dir.path() + "/locales";
        CHECK(QDir().mkpath(localesDir));
        {
          QFile customLocale(localesDir + "/xx-TEST.json");
          CHECK(customLocale.open(QIODevice::WriteOnly));
          customLocale.write(R"({"_meta":{"name":"Test Lang","nativeName":"Test Lang"},"settings.title":"Configurações"})");
        }
        app.i18n.setCustomDir(localesDir);
        app.i18n.reload();
        app.setSetting("language", "xx-TEST");
        CHECK(app.i18n.resolvedLanguage() == "xx-TEST");
        CHECK(app.i18n.t("settings.title") == "Configurações");
        CHECK(app.i18n.t("nav.music") == "Music"); // falls back to en.json for untranslated keys
        app.setSetting("language", "system");

        // uploader-as-artist fallback setting defaults on and controls musicMetadata fallback
        CHECK(app.settings()["useUploaderAsArtist"].toBool() == true);
        const QVariantMap noArtistDetails{{"title", "Podcast Ep 1"}, {"uploader", "Cool Channel"}};
        CHECK(Online::musicMetadata(noArtistDetails, true)["artist"].toString() == "Cool Channel");
        CHECK(Online::musicMetadata(noArtistDetails, true)["origin"].toString() == "uploader-fallback");
        CHECK(Online::musicMetadata(noArtistDetails, false)["artist"].toString() == "Unknown artist");
        const QVariantMap withArtistDetails{{"title", "Track"}, {"artist", "Real Artist"}, {"uploader", "Reuploader"}};
        CHECK(Online::musicMetadata(withArtistDetails, true)["artist"].toString() == "Real Artist");
        CHECK(Online::musicMetadata(withArtistDetails, true)["origin"].toString() == "structured-source");
        app.setSetting("useUploaderAsArtist", false);
        CHECK(app.settings()["useUploaderAsArtist"].toBool() == false);
        app.setSetting("useUploaderAsArtist", true);

        // update notifier only allows github release urls and puts action button without root launch redirect
        CHECK(UpdateNotifier::isAllowedReleaseUrl("https://github.com/Luis-Tanese/SillyPlayer/releases/tag/v1.3.3"));
        CHECK(!UpdateNotifier::isAllowedReleaseUrl("https://evil.example/payload"));
        const QString toastXml = UpdateNotifier::buildWindowsToastXml(
            "SillyPlayer v1.3.3 & More",
            "Ready <now>",
            "Download",
            "https://github.com/Luis-Tanese/SillyPlayer/releases/tag/v1.3.3");
        CHECK(toastXml.startsWith("<toast><visual>"));
        CHECK(!toastXml.contains("launch="));
        CHECK(toastXml.contains("SillyPlayer v1.3.3 &amp; More"));
        CHECK(toastXml.contains("Ready &lt;now&gt;"));
        CHECK(toastXml.contains("content=\"Download\" activationType=\"protocol\" arguments=\"https://github.com/Luis-Tanese/SillyPlayer/releases/tag/v1.3.3\""));

        // Malformed MP3 recovery (>64KiB leading junk) and clear error on truncated ID3-only MP3
        const QString baseMp3 = dir.path() + "/recovery-valid.mp3";
        {
          QProcess gen;
          gen.start("/usr/bin/ffmpeg", {"-y", "-f", "lavfi", "-i", "sine=f=440:d=3", "-ac", "2", "-c:a", "libmp3lame", baseMp3});
          if (gen.waitForFinished(10000) && gen.exitCode() == 0 && QFileInfo(baseMp3).size() > 1000) {
            QFile validFile(baseMp3);
            CHECK(validFile.open(QIODevice::ReadOnly));
            const QByteArray validMp3 = validFile.readAll();
            auto makeId3 = [](int payloadBytes) {
              QByteArray out("ID3\x03\x00\x00", 6);
              out.append(char((payloadBytes >> 21) & 0x7F));
              out.append(char((payloadBytes >> 14) & 0x7F));
              out.append(char((payloadBytes >> 7) & 0x7F));
              out.append(char(payloadBytes & 0x7F));
              out.append(QByteArray(payloadBytes, '\0'));
              return out;
            };
            const QString paddedMp3 = dir.path() + "/padded-70k.mp3";
            {
              QFile f(paddedMp3);
              CHECK(f.open(QIODevice::WriteOnly));
              f.write(makeId3(4096) + QByteArray(70000, '\0') + validMp3);
            }
            Player probePlayer;
            probePlayer.load(paddedMp3, {}, {}, 0, true);
            QElapsedTimer wt; wt.start();
            while (!probePlayer.loaded() && probePlayer.error().isEmpty() && wt.elapsed() < 5000) {
              gui.processEvents(); QThread::msleep(10);
            }
            CHECK(probePlayer.loaded());
            CHECK(probePlayer.error().isEmpty());

            const QString brokenMp3 = dir.path() + "/id3-only-corrupt.mp3";
            {
              QFile f(brokenMp3);
              CHECK(f.open(QIODevice::WriteOnly));
              f.write(makeId3(4096) + QByteArray(200, '\0'));
            }
            probePlayer.load(brokenMp3, {}, {}, 0, true);
            wt.restart();
            while (!probePlayer.loaded() && probePlayer.error().isEmpty() && wt.elapsed() < 5000) {
              gui.processEvents(); QThread::msleep(10);
            }
            CHECK(!probePlayer.loaded());
            CHECK(probePlayer.error().contains("corrupted or incomplete"));

            // hiding the window suppresses UI position ticks while playback position still advances and resyncs on restore
            int hiddenPosTicks = 0;
            int visibleSecTicks = 0;
            QObject::connect(&probePlayer, &Player::positionChanged, [&] { ++hiddenPosTicks; });
            QObject::connect(&probePlayer, &Player::positionSecondChanged, [&] { ++visibleSecTicks; });
            probePlayer.setUiVisible(false);
            probePlayer.load(baseMp3, {}, {}, 0, false);
            wt.restart();
            while ((!probePlayer.loaded() || probePlayer.paused() || probePlayer.position() <= 0.0) && probePlayer.error().isEmpty() && wt.elapsed() < 5000) {
              gui.processEvents(); QThread::msleep(10);
            }
            CHECK(probePlayer.loaded() && !probePlayer.paused());
            // settle initial load/restart events then confirm hidden playback stays silent on positionChanged
            wt.restart();
            while (wt.elapsed() < 120) { gui.processEvents(); QThread::msleep(10); }
            hiddenPosTicks = 0;
            const double posBefore = probePlayer.position();
            wt.restart();
            while (wt.elapsed() < 450 && probePlayer.loaded()) { gui.processEvents(); QThread::msleep(15); }
            CHECK(probePlayer.loaded());
            CHECK(probePlayer.position() > posBefore + 0.15);
            CHECK(hiddenPosTicks <= 1);
            visibleSecTicks = 0;
            probePlayer.setUiVisible(true);
            CHECK(visibleSecTicks >= 1);
            for (bool mono : {true, false}) {
              const auto start = probePlayer.position();
              wt.restart();
              probePlayer.setDsp(true, 0, 0, 0, mono);
              while (wt.elapsed() < 180) { gui.processEvents(); QThread::msleep(10); }
              CHECK(probePlayer.error().isEmpty());
              CHECK(probePlayer.position() - start < wt.elapsed() / 1000.0 + 0.2);
            }
            probePlayer.pausePlayback();
            wt.restart();
            while (wt.elapsed() < 120) { gui.processEvents(); QThread::msleep(10); }
            const auto pausedAt = probePlayer.position();
            for (bool mono : {true, false}) {
              probePlayer.setDsp(true, 0, 0, 0, mono);
              wt.restart();
              while (wt.elapsed() < 120) { gui.processEvents(); QThread::msleep(10); }
              CHECK(probePlayer.paused() && std::abs(probePlayer.position() - pausedAt) < 0.05);
            }
            // live DSP chain test: 10-band EQ + bass/treble shelves + manual boost + alimiter + mono
            probePlayer.setEq(true, QVariantList{3.0, 2.0, 0, 0, -1.5, 0, 0, 0, 2.5, 4.0});
            probePlayer.setDsp(false, 2.0, 3.0, 2.0, true);
            CHECK(probePlayer.activeEqFilter().contains("equalizer=f=80:t=o:w=1.8:g=3.00"));
            CHECK(probePlayer.activeEqFilter().contains("equalizer=f=10000:t=o:w=1.8:g=2.00"));
            CHECK(probePlayer.activeEqFilter().contains("alimiter=limit=0.97"));
            probePlayer.load(baseMp3, {}, {}, 0, false);
            wt.restart();
            while ((!probePlayer.loaded() || probePlayer.position() <= 0.05) && probePlayer.error().isEmpty() && wt.elapsed() < 5000) {
              gui.processEvents(); QThread::msleep(10);
            }
            CHECK(probePlayer.loaded());
            CHECK(probePlayer.error().isEmpty());
            probePlayer.setDsp(true, 0.0, 0.0, 0.0, false);
            probePlayer.setEq(false, QVariantList{0, 0, 0, 0, 0, 0, 0, 0, 0, 0});
            CHECK(probePlayer.activeEqFilter().isEmpty());
            probePlayer.stop();
          }
        }
      }
    }

    // v1.3.4 sync catalog and selective scoped sync checks
    {
      const auto cat = app.sync.catalog();
      CHECK(cat["tracks"].toList().size() >= 3);
      CHECK(cat["collections"].toList().size() >= 1);
      // prepare only one selected track via scopedSnapshot / scoped exchange without hashing the rest of the library
      const QString scopedTrack = "fa1";
      CHECK(store.exec("INSERT OR REPLACE INTO sync_entities(entity,key,revision,payload,author) VALUES('tracks',?,1,?,?)",
                       {scopedTrack, QStringLiteral(R"({"id":"fa1","title":"Scoped Alpha","artist":"Alpha Artist"})"),
                        store.setting("libraryIdentity").toString()}));
      const auto snap = app.sync.scopedSnapshot({scopedTrack}, {}, true);
      const auto snapChanges = snap["changes"].toList();
      CHECK(snapChanges.size() >= 1);
      bool sawFa1 = false, sawFa2 = false;
      for (const auto &v : snapChanges) {
        const auto m = v.toMap();
        if (m["entity"].toString() == "tracks" && m["key"].toString() == "fa1") sawFa1 = true;
        if (m["entity"].toString() == "tracks" && m["key"].toString() == "fa2") sawFa2 = true;
      }
      CHECK(sawFa1 && !sawFa2);
      // scoped exchange succeeds even when unrelated dirty tracks exist
      CHECK(store.exec("INSERT OR REPLACE INTO sync_dirty(entity,key,generation) VALUES('tracks','unrelated-dirty',1)"));
      const auto scopedRes = app.sync.exchange(
          "peer-test",
          QVariantList{QVariantMap{
              {"opId", "scoped-op-1"},
              {"entity", "likes"},
              {"key", scopedTrack},
              {"base", 0},
              {"payload", QVariantMap{{"track", scopedTrack}}},
          }},
          true);
      CHECK(!scopedRes.contains("error"));
      CHECK(scopedRes["results"].toList().size() == 1);
      CHECK(scopedRes["results"].toList().first().toMap()["status"].toString() == "applied");
    }

    // font manager: bundled Noto Sans default, system toggle, persistent custom font import & reload
    {
      CHECK(app.fonts.defaultFamily() == "Noto Sans" && app.fonts.selectedId() == "default" && app.fonts.activeFamily() == "Noto Sans" && app.fonts.options().size() >= 2);
      app.fonts.selectFont("system"); CHECK(app.fonts.selectedId() == "system");
      app.fonts.selectFont("default"); CHECK(app.fonts.activeFamily() == "Noto Sans");
      const QString bundledPath = FontManager::bundledFontDir() + "/NotoSans-Regular.ttf";
      QFile bundledRes(bundledPath); CHECK(!FontManager::bundledFontDir().isEmpty() && bundledRes.open(QIODevice::ReadOnly));
      const QString tmpFontPath = dir.path() + "/ImportedTestFont.ttf";
      { QFile out(tmpFontPath); CHECK(out.open(QIODevice::WriteOnly)); out.write(bundledRes.readAll()); }
      CHECK(!app.fonts.importFontFile(dir.path() + "/not-a-font.txt")["ok"].toBool());
      const auto imp = app.fonts.importFontFile(tmpFontPath);
      const QString savedFile = imp["fileName"].toString();
      CHECK(imp["ok"].toBool() && !savedFile.isEmpty() && QFileInfo::exists(app.fonts.fontsDir() + "/" + savedFile) && app.fonts.selectedId() == "custom:" + savedFile);
      { FontManager reloaded(&store, dir.path()); CHECK(reloaded.customFonts().size() == 1 && reloaded.selectedId() == "custom:" + savedFile && !reloaded.activeFamily().isEmpty()); }
      CHECK(app.fonts.removeCustomFont(savedFile)["ok"].toBool() && app.fonts.selectedId() == "default" && app.fonts.activeFamily() == "Noto Sans");
    }
    // sync speed helpers: gzip round-trip, zip-bomb guard, and USB sync probe
    {
      QByteArray sampleJson;
      for (int i = 0; i < 400; ++i) sampleJson += R"({"id":"track-)" + QByteArray::number(i) + R"(","title":"Repeated Song Title","artist":"Same Artist"},)";
      const QByteArray gz = SyncManager::gzipCompress(sampleJson);
      QByteArray inflated, tiny;
      CHECK(!gz.isEmpty() && gz.size() < sampleJson.size() / 4 && SyncManager::gzipDecompress(gz, &inflated) && inflated == sampleJson);
      CHECK(!SyncManager::gzipDecompress(gz, &tiny, 128) && !SyncManager::gzipDecompress(QByteArray("not-gzip-data"), &tiny));
      const auto usbRes = app.sync.enableUsbSync();
      CHECK(usbRes.contains("ok") && usbRes.contains("message"));
      // test on an ephemeral port so desktop_tests passes even while SillyPlayer is open on port 43817
      {
        SyncManager ephemeralSync(&store, nullptr, 0);
        ephemeralSync.setEnabled(true);
        CHECK(ephemeralSync.enabled() && ephemeralSync.addresses().contains("127.0.0.1"));
        ephemeralSync.pair("127.0.0.1");
        CHECK(ephemeralSync.pairingLink().contains("127.0.0.1%3A") || ephemeralSync.pairingLink().contains("127.0.0.1:"));
        ephemeralSync.shutdown();
      }
      const auto parsedAdb = SyncManager::parseAdbDevices(
          "* daemon not running; starting now at tcp:5037\r\n"
          "* daemon started successfully\r\n"
          "List of devices attached\r\n"
          "R58M912345X\tdevice\r\n"
          "FA7891A00123\tunauthorized\r\n"
          "emulator-5554\toffline\r\n"
          "????????????\tno permissions\r\n"
          "192.168.1.9:5555\tdevice\r\n");
      CHECK(parsedAdb["ready"].toStringList() == (QStringList{"R58M912345X", "192.168.1.9:5555"}));
      CHECK(parsedAdb["unauthorized"].toInt() == 1 && parsedAdb["offline"].toInt() == 1 && parsedAdb["noPermissions"].toInt() == 1);
    }
    // per-device EQ presets and AutoEQ parsers
    {
      app.applyEq(true, QVariantList{5.0, 3.0, 0, 0, -2.0, 0, 0, 0, 1.0, 2.0}, "Custom");
      app.applyDsp(false, -1.5, 4.0, 2.5, true);
      app.saveDeviceEqPreset("test-headphones");
      app.applyEq(false, QVariantList{0, 0, 0, 0, 0, 0, 0, 0, 0, 0}, "Flat");
      app.applyDsp(true, 0.0, 0.0, 0.0, false);
      app.setAudioDevice("test-headphones");
      CHECK(app.settings()["eqEnabled"].toBool() && qFuzzyCompare(app.settings()["eqBass"].toDouble(), 4.0) &&
            qFuzzyCompare(app.settings()["eqTreble"].toDouble(), 2.5) && app.settings()["monoAudio"].toBool());
      app.clearDeviceEqPreset("test-headphones"); app.setAudioDevice("auto");
      app.applyEq(false, QVariantList{0, 0, 0, 0, 0, 0, 0, 0, 0, 0}, "Flat"); app.applyDsp(true, 0.0, 0.0, 0.0, false);
      const auto parsedIdx = AutoEq::parseIndex("- [Sennheiser HD 600](./oratory1990/over-ear/Sennheiser%20HD%20600)\n- [Sony WH-1000XM4](./crinacle/over-ear/Sony%20WH-1000XM4)\n");
      CHECK(parsedIdx.size() == 2 && parsedIdx[0].name == "Sennheiser HD 600" && parsedIdx[0].source == "oratory1990");
      const auto pf = AutoEq::parseProfileText("Preamp: -4.2 dB\nFilter 1: ON PK Fc 31 Hz Gain 3.5 dB Q 1.41\nFilter 2: ON PK Fc 1000 Hz Gain -2.0 dB Q 1.41\nFilter 3: ON PK Fc 16000 Hz Gain 4.0 dB Q 1.41\n");
      const auto fg = pf["gains"].toList();
      CHECK(pf["ok"].toBool() && qFuzzyCompare(pf["preamp"].toDouble(), -4.2) && fg.size() == 10 &&
            qFuzzyCompare(fg[0].toDouble(), 3.5) && qFuzzyCompare(fg[5].toDouble(), -2.0) && qFuzzyCompare(fg[9].toDouble(), 4.0));
      const auto pg = AutoEq::parseProfileText("GraphicEQ: 25 4.0; 31 3.0; 1000 -1.5; 16000 2.0");
      CHECK(pg["ok"].toBool() && pg["gains"].toList().size() == 10 && qFuzzyCompare(pg["gains"].toList()[0].toDouble(), 3.0));
    }
    // smart shuffle song and artist exclusions
    {
      const QVector<SmartShuffleItem> items{{0, "Artist A", 0, "t0"}, {1, "Artist B", 0, "t1"}, {2, "Artist C, Excluded Feat", 0, "t2"}, {3, "Artist D", 0, "t3"}};
      const auto filtered = filterSmartShuffleExclusions(items, {"t1"}, {"excluded feat"});
      CHECK(filtered.size() == 2 && filtered[0].trackId == "t0" && filtered[1].trackId == "t3");
      CHECK(filterSmartShuffleExclusions(items, {"t0", "t1", "t2", "t3"}, {}).size() == 4);
      app.toggleExcludeTrackFromShuffle("fa1"); app.toggleExcludeArtistFromShuffle("ANGUISH");
      CHECK(app.isTrackExcludedFromShuffle("fa1") && app.isArtistExcludedFromShuffle("anguish") && !app.excludedShuffleTrackDetails().isEmpty());
      app.clearShuffleExclusions();
      CHECK(!app.isTrackExcludedFromShuffle("fa1") && !app.isArtistExcludedFromShuffle("ANGUISH"));
    }
    // scrobbler (listenbrainz + BYO-key lastfm) and private mode
    {
      CHECK(Scrobbler::normalizeBaseUrl("") == "https://api.listenbrainz.org" && Scrobbler::normalizeBaseUrl("lb.example.org/") == "https://lb.example.org");
      const ScrobbleTrack st{"Nightcall", "Kavinsky", "OutRun", 258, 1700000100};
      const auto np = QJsonDocument::fromJson(Scrobbler::buildListenBrainzPayload({st}, true)).object();
      const auto single = QJsonDocument::fromJson(Scrobbler::buildListenBrainzPayload({st}, false)).object();
      const auto batch = QJsonDocument::fromJson(Scrobbler::buildListenBrainzPayload({st, st}, false)).object();
      CHECK(np["listen_type"].toString() == "playing_now" && !np["payload"].toArray().first().toObject().contains("listened_at"));
      CHECK(single["listen_type"].toString() == "single" && single["payload"].toArray().first().toObject()["listened_at"].toVariant().toLongLong() == 1700000100);
      CHECK(batch["listen_type"].toString() == "import" && batch["payload"].toArray().size() == 2);
      const QString sig1 = Scrobbler::signLastFmParams({{"method", "track.scrobble"}, {"api_key", "key123"}, {"format", "json"}}, "sec456");
      const QString sig2 = Scrobbler::signLastFmParams({{"api_key", "key123"}, {"method", "track.scrobble"}}, "sec456");
      CHECK(sig1 == sig2 && sig1.size() == 32);
      app.setSettings({{"listenBrainzEnabled", true}, {"listenBrainzToken", "test-token"}, {"listenBrainzUrl", "http://127.0.0.1:1"}, {"privateMode", true}});
      const int qBefore = app.scrobbler.queuedCount();
      app.scrobbler.enqueueScrobble(st); CHECK(app.scrobbler.queuedCount() == qBefore);
      int qualifiedCount = 0;
      auto qConn = QObject::connect(&app.listening, &Listening::playQualified, [&] { ++qualifiedCount; });
      app.listening.begin("fa1"); app.listening.observe({1, 0, 0.0, 120.0, true, 1.0}, 1000, 1700001000000LL);
      app.listening.observe({1, 0, 45.0, 120.0, true, 1.0}, 46000, 1700001045000LL); app.listening.flush();
      CHECK(qualifiedCount == 0);
      app.setSetting("privateMode", false);
      app.listening.begin("fa1"); app.listening.observe({2, 0, 0.0, 120.0, true, 1.0}, 50000, 1700001050000LL);
      app.listening.observe({2, 0, 45.0, 120.0, true, 1.0}, 95000, 1700001095000LL); app.listening.flush();
      CHECK(qualifiedCount == 1 && app.scrobbler.queuedCount() == qBefore + 1); QObject::disconnect(qConn);
      app.scrobbler.enqueueScrobble(st); CHECK(app.scrobbler.queuedCount() == qBefore + 2);
      app.setSettings({{"listenBrainzEnabled", false}, {"listenBrainzToken", ""}, {"listenBrainzUrl", "https://api.listenbrainz.org"}});
    }
    // lyrics parser, plausibility checks, and timeline scaling
    {
      CHECK(!LyricsManager::looksSynced("[Verse 1]\nHello world\n[Chorus]\nSing along"));
      CHECK(LyricsManager::looksSynced("[00:10.00]First line\n[00:15.50]Second line"));
      const QString lrc =
          "[offset:+250]\n"
          "[length:03:20.00]\n"
          "[00:10.00][00:40.00]Chorus line\n"
          "[00:20.00]Verse line\n"
          "[00:25.00]Synced by Someone\n"
          "[03:10.00]Outro line\n";
      const auto parsed = LyricsManager::parse(lrc, 160.0);
      CHECK(parsed.synced && parsed.tagOffsetMs == 250 && parsed.lengthMs == 200000);
      // 4 lines after stripping credit line and expanding multi-timestamp chorus
      CHECK(parsed.lines.size() == 4);
      // timestamps scaled by 160 / 200 = 0.8 for nightcore/sped-up playback
      CHECK(parsed.lines[0].timeMs == 8000 && parsed.lines[0].text == "Chorus line");
      CHECK(parsed.lines[1].timeMs == 16000 && parsed.lines[1].text == "Verse line");
      CHECK(parsed.lines[2].timeMs == 32000 && parsed.lines[2].text == "Chorus line");
      CHECK(parsed.lines[3].timeMs == 152000 && parsed.lines[3].text == "Outro line");
      CHECK(LyricsManager::isPlausible(parsed, 160.0));
      CHECK(LyricsManager::timelineMisfit(parsed, 160.0) < 0.1);
      const auto tooShort = LyricsManager::parse("[00:10.00]A\n[00:30.00]B\n");
      CHECK(!LyricsManager::isPlausible(tooShort, 180.0));
      CHECK(LyricsManager::timelineMisfit(tooShort, 180.0) > 0.5);
    }
    // spotify url parsing and candidate matching
    {
      const QString id = "37i9dQZF1DXcBWIGoYBM5M";
      const auto pl = SpotifyImporter::parseUrl("https://open.spotify.com/playlist/" + id + "?si=abc");
      CHECK(pl["kind"].toString() == "playlist" && pl["id"].toString() == id);
      const auto al = SpotifyImporter::parseUrl("https://open.spotify.com/album/" + id);
      CHECK(al["kind"].toString() == "album" && al["id"].toString() == id);
      const auto tr = SpotifyImporter::parseUrl("https://open.spotify.com/track/" + id);
      CHECK(tr["kind"].toString() == "track" && tr["id"].toString() == id);
      const auto intl = SpotifyImporter::parseUrl("https://open.spotify.com/intl-de/playlist/" + id);
      CHECK(intl["kind"].toString() == "playlist" && intl["id"].toString() == id);
      const auto uri = SpotifyImporter::parseUrl("spotify:track:" + id);
      CHECK(uri["kind"].toString() == "track" && uri["id"].toString() == id && uri["url"].toString() == "https://open.spotify.com/track/" + id);
      const auto shortLink = SpotifyImporter::parseUrl("https://spotify.link/abc123");
      CHECK(shortLink["kind"].toString() == "short");
      CHECK(SpotifyImporter::parseUrl("https://example.com/playlist/" + id).isEmpty());
      CHECK(SpotifyImporter::parseUrl("not a url").isEmpty());

      SpotifyMatcher::Target tgt;
      tgt.title = "Midnight City";
      tgt.artist = "M83";
      tgt.artists = {"M83"};
      tgt.durationSec = 243.0;
      const QVector<SpotifyMatcher::Candidate> cands{
          {"c0", "Midnight City (Live Remix)", "Fan Channel", "https://youtube.com/watch?v=0", 243.0, 500000, false, -1},
          {"c1", "Midnight City", "M83 - Topic", "https://youtube.com/watch?v=1", 243.0, 100000, true, -1},
          {"c2", "Midnight City", "M83 - Topic", "https://youtube.com/watch?v=2", 420.0, 900000, true, -1},
      };
      CHECK(SpotifyMatcher::scoreCandidate(tgt, cands[1]) > SpotifyMatcher::scoreCandidate(tgt, cands[0]));
      CHECK(SpotifyMatcher::scoreCandidate(tgt, cands[2]) < 0.0);
      CHECK(SpotifyMatcher::pickBest(tgt, cands) == 1);
    }
    // sync round-trip for lyrics keeps manual picks over auto-fetched and syncs offsetMs
    {
      const QString tid = "fa1";
      store.exec("DELETE FROM track_lyrics WHERE track=?", {tid});
      const auto autoRes = app.sync.exchange(
          "peer-lyrics",
          QVariantList{QVariantMap{
              {"opId", "lyr-op-1"},
              {"entity", "lyrics"},
              {"key", tid},
              {"base", 0},
              {"payload", QVariantMap{{"track", tid}, {"lyrics", "[00:05.00]Auto"}, {"isSynced", true}, {"source", "lrclib"}, {"offsetMs", 150}, {"picked", false}, {"suppressed", false}, {"fetchedAt", 100}, {"updatedAt", 100}}},
          }},
          true);
      CHECK(!autoRes.contains("error") && autoRes["results"].toList().first().toMap()["status"].toString() == "applied");
      const auto manualRes = app.sync.exchange(
          "peer-lyrics",
          QVariantList{QVariantMap{
              {"opId", "lyr-op-2"},
              {"entity", "lyrics"},
              {"key", tid},
              {"base", 1},
              {"payload", QVariantMap{{"track", tid}, {"lyrics", "[00:05.00]Manual"}, {"isSynced", true}, {"source", "manual"}, {"offsetMs", -300}, {"picked", true}, {"suppressed", false}, {"fetchedAt", 50}, {"updatedAt", 50}}},
          }},
          true);
      CHECK(!manualRes.contains("error") && manualRes["results"].toList().first().toMap()["status"].toString() == "applied");
      const auto staleAuto = app.sync.exchange(
          "peer-lyrics",
          QVariantList{QVariantMap{
              {"opId", "lyr-op-3"},
              {"entity", "lyrics"},
              {"key", tid},
              {"base", 2},
              {"payload", QVariantMap{{"track", tid}, {"lyrics", "[00:05.00]Newer Auto"}, {"isSynced", true}, {"source", "lrclib"}, {"offsetMs", 900}, {"picked", false}, {"suppressed", false}, {"fetchedAt", 999}, {"updatedAt", 999}}},
          }},
          true);
      CHECK(!staleAuto.contains("error"));
      const auto row = store.rows("SELECT lyrics,source,offsetMs,picked FROM track_lyrics WHERE track=?", {tid}).value(0).toMap();
      CHECK(row["lyrics"].toString() == "[00:05.00]Manual");
      CHECK(row["source"].toString() == "manual");
      CHECK(row["offsetMs"].toInt() == -300);
      CHECK(row["picked"].toInt() == 1);
      store.exec("DELETE FROM track_lyrics WHERE track=?", {tid});
    }

    const auto resetRes = app.resetDesktopLibrary(false);
    if (!resetRes["ok"].toBool()) qWarning("resetDesktopLibrary failed: %s", qPrintable(resetRes["message"].toString()));
    CHECK(resetRes["ok"].toBool() == true);
    CHECK(store.rows("SELECT id FROM tracks").isEmpty());
    CHECK(store.rows("SELECT id FROM collections").isEmpty());
  }
  {
    QTcpServer server;CHECK(server.listen(QHostAddress::LocalHost));
    const QByteArray wave = QByteArray::fromHex("52494646a43e000057415645666d74201000000001000100401f0000803e00000200100064617461803e0000") + QByteArray(16000, '\0');
    QObject::connect(&server,&QTcpServer::newConnection,[&] {
      auto socket=server.nextPendingConnection();
      QObject::connect(socket,&QTcpSocket::readyRead,socket,[socket,wave] {
        const auto request=socket->readAll();
        const bool missing=request.contains("/missing");
        const QByteArray body=missing ? QByteArray("Unavailable") : wave;
        socket->write((missing ? QByteArray("HTTP/1.1 404 Not Found\r\n") : QByteArray("HTTP/1.1 200 OK\r\n"))+"Content-Type: audio/wav\r\nContent-Length: "+QByteArray::number(body.size())+"\r\nConnection: close\r\n\r\n"+body);
        socket->disconnectFromHost();
      });
      QObject::connect(socket,&QTcpSocket::disconnected,socket,&QObject::deleteLater);
    });
    for (const auto &action:QStringList{"audio","missing","cancel"}) {
      DirectTransfer transfer;
      QString state,path,message;
      QObject::connect(&transfer,&DirectTransfer::finished,[&](const QString &status,const QString &file,const QString &error){state=status;path=file;message=error;});
      transfer.start({{"id",action},{"destination",dir.path()+"/downloads"},{"url",QString("http://127.0.0.1:%1/%2").arg(server.serverPort()).arg(action)}});
      if(action=="cancel") transfer.stop("Cancelled");
      QElapsedTimer timer;timer.start();
      while(state.isEmpty() && timer.elapsed()<20000){gui.processEvents();QThread::msleep(5);}
      if(action=="audio") {CHECK(state=="Completed");CHECK(QFileInfo(path).size()==wave.size());}
      else if(action=="missing") {CHECK(state=="Failed");CHECK(!message.isEmpty());}
      else CHECK(state=="Cancelled");
    }
  }
  // youtube innertube visionos parser and unicode-safe filename regressions
  {
    const QByteArray samplePlayer = R"json({
      "playabilityStatus": {"status": "OK"},
      "videoDetails": {
        "videoId": "qPeEmvDtBf8",
        "title": "Memories of You - Lyrics Français - Persona 3 Reload",
        "author": "Persora",
        "lengthSeconds": "396",
        "isLiveContent": false,
        "thumbnail": {"thumbnails": [{"url": "https://i.ytimg.com/vi/qPeEmvDtBf8/hqdefault.jpg", "width": 480, "height": 360}]}
      },
      "streamingData": {
        "adaptiveFormats": [
          {"itag": 140, "url": "https://rr2.googlevideo.com/videoplayback?expire=2000000000&itag=140", "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"", "bitrate": 130000, "averageBitrate": 129500, "contentLength": "6398610", "audioTrack": {"audioIsDefault": true}},
          {"itag": 251, "url": "https://rr2.googlevideo.com/videoplayback?expire=2000000000&itag=251-dub", "mimeType": "audio/webm; codecs=\"opus\"", "bitrate": 160000, "averageBitrate": 155000, "contentLength": "7000000", "audioTrack": {"audioIsDefault": false}},
          {"itag": 251, "url": "https://rr2.googlevideo.com/videoplayback?expire=2000000000&itag=251-orig", "mimeType": "audio/webm; codecs=\"opus\"", "bitrate": 148345, "averageBitrate": 136000, "contentLength": "6655823", "audioTrack": {"audioIsDefault": true}}
        ]
      }
    })json";
    const auto parsed = YouTubeInnerTube::parsePlayerResponse(samplePlayer, "qPeEmvDtBf8");
    CHECK(parsed.ok);
    CHECK(parsed.fatalError.isEmpty());
    CHECK(parsed.details["id"].toString() == "qPeEmvDtBf8");
    CHECK(parsed.details["title"].toString() == QString::fromUtf8("Memories of You - Lyrics Français - Persona 3 Reload"));
    CHECK(parsed.details["url"].toString().contains("itag=251-orig"));
    CHECK(parsed.details["ext"].toString() == "webm");
    CHECK(parsed.details["filesize"].toLongLong() == 6655823);
    CHECK(parsed.details["http_headers"].toMap()["User-Agent"].toString() == YouTubeInnerTube::userAgent());
    CHECK(parsed.details["innertube"].toBool());

    const auto mismatch = YouTubeInnerTube::parsePlayerResponse(samplePlayer, "dQw4w9WgXcQ");
    CHECK(!mismatch.ok);

    const auto live = YouTubeInnerTube::parsePlayerResponse(
        R"({"playabilityStatus":{"status":"OK"},"videoDetails":{"videoId":"qPeEmvDtBf8","isLiveContent":true}})", "qPeEmvDtBf8");
    CHECK(!live.ok);
    CHECK(live.fatalError.contains("Live streams"));

    const auto login = YouTubeInnerTube::parsePlayerResponse(
        R"({"playabilityStatus":{"status":"LOGIN_REQUIRED"}})", "qPeEmvDtBf8");
    CHECK(!login.ok);
    CHECK(login.needsVisitorRefresh);

    const QString frName = YouTubeDownload::safeFilename(
        QString::fromUtf8("Memories of You - Lyrics Français - Persona 3 Reload"), "qPeEmvDtBf8", "12345678-aaaa-bbbb", "opus");
    CHECK(frName == QString::fromUtf8("Memories of You - Lyrics Français - Persona 3 Reload [qPeEmvDtBf8] 12345678.opus"));
    const QString longName = YouTubeDownload::safeFilename(QString(180, 'a'), "qPeEmvDtBf8", "12345678-aaaa-bbbb", "opus");
    CHECK(longName.endsWith(" [qPeEmvDtBf8] 12345678.opus"));
    CHECK(longName.size() < 140);

    // verify YouTubeInnerTube rotates poisoned visitor buckets on HEAD 403 and falls back when all fail
    {
      QTcpServer server;
      CHECK(server.listen(QHostAddress::LocalHost, 0));
      const QString base = QStringLiteral("http://127.0.0.1:%1").arg(server.serverPort());
      int visitorSeq = 0;
      bool always403 = false;
      QObject::connect(&server, &QTcpServer::newConnection, &server, [&] {
        while (auto *sock = server.nextPendingConnection()) {
          auto buf = std::make_shared<QByteArray>();
          QObject::connect(sock, &QTcpSocket::readyRead, sock, [sock, buf, &visitorSeq, &always403, base] {
            buf->append(sock->readAll());
            const int headerEnd = buf->indexOf("\r\n\r\n");
            if (headerEnd < 0) return;
            const QByteArray head = buf->left(headerEnd);
            int contentLen = 0;
            QString visitorHdr;
            for (const auto &line : head.split('\n')) {
              const QByteArray trimmed = line.trimmed();
              if (trimmed.toLower().startsWith("content-length:"))
                contentLen = trimmed.mid(15).trimmed().toInt();
              else if (trimmed.toLower().startsWith("x-goog-visitor-id:"))
                visitorHdr = QString::fromUtf8(trimmed.mid(18).trimmed());
            }
            if (buf->size() < headerEnd + 4 + contentLen) return;
            const QList<QByteArray> parts = head.split('\n').first().trimmed().split(' ');
            const QByteArray method = parts.value(0);
            const QByteArray path = parts.value(1);
            QByteArray statusLine = "HTTP/1.1 200 OK\r\n";
            QByteArray body;
            if (path.startsWith("/visitor")) {
              const int n = ++visitorSeq;
              body = QStringLiteral(R"({"responseContext":{"visitorData":"vis-%1"}})").arg(n).toUtf8();
            } else if (path.startsWith("/player")) {
              const QString streamUrl = base + "/stream/" + visitorHdr;
              body = QStringLiteral(
                         R"({"playabilityStatus":{"status":"OK"},"videoDetails":{"videoId":"qPeEmvDtBf8","title":"Song","author":"Artist","lengthSeconds":"180","isLiveContent":false},"streamingData":{"adaptiveFormats":[{"itag":251,"url":"%1","mimeType":"audio/webm; codecs=\"opus\"","bitrate":136000,"averageBitrate":136000,"contentLength":"3400000"}]}})")
                         .arg(streamUrl)
                         .toUtf8();
            } else if (path.startsWith("/stream/")) {
              CHECK(method == "HEAD");
              if (always403 || path == "/stream/vis-1" || path == "/stream/vis-2")
                statusLine = "HTTP/1.1 403 Forbidden\r\n";
            } else {
              statusLine = "HTTP/1.1 404 Not Found\r\n";
            }
            QByteArray resp = statusLine + "Content-Type: application/json\r\nContent-Length: " +
                              QByteArray::number(body.size()) + "\r\nConnection: close\r\n\r\n";
            if (method != "HEAD") resp += body;
            sock->write(resp);
            sock->disconnectFromHost();
          });
          QObject::connect(sock, &QTcpSocket::disconnected, sock, &QObject::deleteLater);
        }
      });

      YouTubeInnerTube yt;
      yt.setEndpoints(base + "/visitor", base + "/player");
      QVariantMap gotDetails;
      bool gotFallback = false;
      bool finished = false;
      QEventLoop loop;
      yt.extract("qPeEmvDtBf8", [&](const QVariantMap &d, const QString &err, bool fb) {
        CHECK(err.isEmpty());
        gotDetails = d;
        gotFallback = fb;
        finished = true;
        loop.quit();
      });
      QTimer::singleShot(5000, &loop, &QEventLoop::quit);
      if (!finished) loop.exec();
      CHECK(finished && !gotFallback);
      CHECK(gotDetails["url"].toString().endsWith("/stream/vis-3"));
      CHECK(visitorSeq == 3);

      // stale invalidation for vis-1 must keep vis-3 cached
      yt.invalidateVisitor("vis-1");
      finished = false;
      yt.extract("qPeEmvDtBf8", [&](const QVariantMap &d, const QString &, bool fb) {
        gotDetails = d;
        gotFallback = fb;
        finished = true;
        loop.quit();
      });
      QTimer::singleShot(5000, &loop, &QEventLoop::quit);
      if (!finished) loop.exec();
      CHECK(finished && !gotFallback && visitorSeq == 3);

      // when every visitor returns 403, fall back cleanly after 5 attempts
      always403 = true;
      yt.invalidateVisitor();
      visitorSeq = 0;
      finished = false;
      yt.extract("qPeEmvDtBf8", [&](const QVariantMap &, const QString &err, bool fb) {
        CHECK(err.isEmpty());
        gotFallback = fb;
        finished = true;
        loop.quit();
      });
      QTimer::singleShot(5000, &loop, &QEventLoop::quit);
      if (!finished) loop.exec();
      CHECK(finished && gotFallback && visitorSeq == 5);
    }
  }
  puts("Desktop regression checks passed");
}
