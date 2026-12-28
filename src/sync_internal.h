#pragma once
#include <QByteArray>
#include <QString>
#include <QVariant>
#include <QVariantList>
#include <QVariantMap>
#include <atomic>
#include <memory>

// shared internal helpers for the split SyncManager translation units
namespace SyncInternal {
QByteArray json(const QVariant &value);
QVariant decode(const QByteArray &data);
QString randomToken();
QString hashToken(const QString &value);
QString hashFile(const QString &path);
bool validHash(const QString &hash);
bool syncValuesEqual(const QVariant &a, const QVariant &b);
QString filePath(QString path);
QString uuid();
QVariantMap hashPrepareBatch(const QVariantList &items, const QVariantMap &byPath,
                             const std::shared_ptr<std::atomic_bool> &stop);
} // namespace SyncInternal
