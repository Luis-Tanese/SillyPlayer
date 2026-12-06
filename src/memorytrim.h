#pragma once
#include <QPixmapCache>
#include <QtGlobal>

#if defined(__GLIBC__)
#include <malloc.h>
#elif defined(Q_OS_WIN)
#include <malloc.h>
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#endif

namespace MemoryTrim {

// configure allocator before threads start so bursts (decoded covers, qml startup, scans) return to the os
inline void configureAllocator() {
#if defined(__GLIBC__)
  // keep thread arenas low so background workers do not pin 64 mib arenas each
  mallopt(M_ARENA_MAX, 2);
  // pin mmap threshold at 64 kib so images and buffers unmap immediately on free instead of raising glibc's dynamic threshold
  mallopt(M_MMAP_THRESHOLD, 64 * 1024);
  mallopt(M_TRIM_THRESHOLD, 64 * 1024);
#endif
}

inline void releaseToOs(bool deep = false) {
  if (deep) QPixmapCache::clear();
#if defined(__GLIBC__)
  malloc_trim(0);
#elif defined(Q_OS_WIN)
  _heapmin();
  if (deep) SetProcessWorkingSetSize(GetCurrentProcess(), SIZE_T(-1), SIZE_T(-1));
#endif
}

} // namespace MemoryTrim
