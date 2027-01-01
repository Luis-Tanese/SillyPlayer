#include "crashhandler.h"
#include "errorlog.h"
#include <QCoreApplication>
#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QSaveFile>
#include <QSysInfo>
#include <QUuid>
#include <algorithm>
#include <atomic>
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <exception>

#ifdef Q_OS_WIN
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <dbghelp.h>
#include <cstdlib>
#elif defined(Q_OS_LINUX)
#include <ctime>
#include <dlfcn.h>
#include <execinfo.h>
#include <fcntl.h>
#include <sys/syscall.h>
#include <unistd.h>
#endif

namespace CrashHandler {
namespace {

constexpr int kBreadcrumbCount = 32;
constexpr int kBreadcrumbLen = 160;
constexpr int kPathCap = 1024;
constexpr int kReportCap = 16384;
constexpr int kRetentionDays = 7;

struct BreadcrumbSlot {
  int64_t utcMs = 0;
  char text[kBreadcrumbLen]{};
};

// keep all crash state in static storage so fatal handlers never depend on heap allocations
struct CrashState {
  std::atomic<bool> installed{false};
  std::atomic_flag handling = ATOMIC_FLAG_INIT;
  std::atomic_flag crumbLock = ATOMIC_FLAG_INIT;

  BreadcrumbSlot crumbs[kBreadcrumbCount]{};
  uint32_t crumbWrite = 0;

  char version[64]{};
  char qtVersion[64]{};
  char osInfo[128]{};
  char arch[32]{};
  char graphics[64]{};
  char sessionId[48]{};
  char sessionStartUtc[32]{};
  int64_t sessionStartMs = 0;
  uint64_t pid = 0;
  uint64_t mainThreadId = 0;

#ifdef Q_OS_WIN
  wchar_t crashPathW[kPathCap]{};
  wchar_t dumpPathW[kPathCap]{};
  wchar_t errorLogPathW[kPathCap]{};
  LPTOP_LEVEL_EXCEPTION_FILTER prevSehFilter = nullptr;
#else
  char crashPath[kPathCap]{};
  char errorLogPath[kPathCap]{};
#endif
  QString dataDir;
  QString crashPathQ;
  QString dumpPathQ;
  QString sessionPathQ;
};

CrashState g;

#ifdef Q_OS_LINUX
alignas(16) unsigned char gAltStack[64 * 1024];
#endif

void copyCstr(char *dst, size_t cap, const char *src) {
  if (!dst || cap == 0) return;
  if (!src) {
    dst[0] = '\0';
    return;
  }
  size_t i = 0;
  while (i + 1 < cap && src[i] != '\0') {
    dst[i] = src[i];
    ++i;
  }
  dst[i] = '\0';
}

struct BufWriter {
  char *buf;
  size_t cap;
  size_t len = 0;

  void putChar(char c) {
    if (len + 1 < cap) buf[len++] = c;
    buf[len] = '\0';
  }
  void putStr(const char *s) {
    if (!s) return;
    while (*s && len + 1 < cap) buf[len++] = *s++;
    buf[len] = '\0';
  }
  void putDec(uint64_t v) {
    char tmp[24];
    int n = 0;
    do {
      tmp[n++] = char('0' + (v % 10));
      v /= 10;
    } while (v && n < 24);
    while (n > 0) putChar(tmp[--n]);
  }
  void putSigned(int64_t v) {
    if (v < 0) {
      putChar('-');
      putDec(uint64_t(-(v + 1)) + 1);
    } else {
      putDec(uint64_t(v));
    }
  }
  void putHex(uint64_t v, int minDigits = 0) {
    static constexpr char kHex[] = "0123456789abcdef";
    char tmp[16];
    int n = 0;
    do {
      tmp[n++] = kHex[v & 0xF];
      v >>= 4;
    } while (v && n < 16);
    while (n < minDigits && n < 16) tmp[n++] = '0';
    while (n > 0) putChar(tmp[--n]);
  }
  void putPad2(int v) {
    if (v < 0) v = 0;
    putChar(char('0' + (v / 10) % 10));
    putChar(char('0' + (v % 10)));
  }
  void putPad3(int v) {
    if (v < 0) v = 0;
    putChar(char('0' + (v / 100) % 10));
    putChar(char('0' + (v / 10) % 10));
    putChar(char('0' + (v % 10)));
  }
  void putPad4(int v) {
    if (v < 0) v = 0;
    putChar(char('0' + (v / 1000) % 10));
    putChar(char('0' + (v / 100) % 10));
    putChar(char('0' + (v / 10) % 10));
    putChar(char('0' + (v % 10)));
  }
};

void formatUtcFromMs(int64_t utcMs, char out[32]) {
  if (utcMs <= 0) {
    copyCstr(out, 32, "unknown");
    return;
  }
  const int64_t secs = utcMs / 1000;
  const int ms = int(utcMs % 1000);
  // civil-from-days avoids non-async-signal-safe gmtime locks during crashes
  const int64_t z = (secs >= 0 ? secs / 86400 : (secs - 86399) / 86400) + 719468;
  const int64_t era = (z >= 0 ? z : z - 146096) / 146097;
  const unsigned doe = unsigned(z - era * 146097);
  const unsigned yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
  const int y = int(yoe) + int(era) * 400;
  const unsigned doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
  const unsigned mp = (5 * doy + 2) / 153;
  const unsigned d = doy - (153 * mp + 2) / 5 + 1;
  const unsigned m = mp + (mp < 10 ? 3 : -9);
  const int year = y + (m <= 2 ? 1 : 0);
  int64_t rem = secs % 86400;
  if (rem < 0) rem += 86400;
  const int hour = int(rem / 3600);
  const int min = int((rem % 3600) / 60);
  const int sec = int(rem % 60);
  BufWriter w{out, 32};
  w.putPad4(year);
  w.putChar('-');
  w.putPad2(int(m));
  w.putChar('-');
  w.putPad2(int(d));
  w.putChar('T');
  w.putPad2(hour);
  w.putChar(':');
  w.putPad2(min);
  w.putChar(':');
  w.putPad2(sec);
  w.putChar('.');
  w.putPad3(ms);
  w.putChar('Z');
}

int64_t currentUtcMsCrashSafe() {
#ifdef Q_OS_WIN
  FILETIME ft{};
  GetSystemTimeAsFileTime(&ft);
  const uint64_t t = (uint64_t(ft.dwHighDateTime) << 32) | uint64_t(ft.dwLowDateTime);
  // convert windows 100ns ticks since 1601-01-01 into unix ms
  constexpr uint64_t kEpochDiff = 116444736000000000ULL;
  return t >= kEpochDiff ? int64_t((t - kEpochDiff) / 10000ULL) : 0;
#elif defined(Q_OS_LINUX)
  struct timespec ts{};
  if (clock_gettime(CLOCK_REALTIME, &ts) == 0)
    return int64_t(ts.tv_sec) * 1000 + int64_t(ts.tv_nsec / 1000000);
  return 0;
#else
  return 0;
#endif
}

uint64_t currentThreadIdCrashSafe() {
#ifdef Q_OS_WIN
  return uint64_t(GetCurrentThreadId());
#elif defined(Q_OS_LINUX)
  return uint64_t(syscall(SYS_gettid));
#else
  return 0;
#endif
}

void writeBreadcrumbsToReport(BufWriter &w) {
  // bounded spin so crashing while another thread holds crumbLock never deadlocks the crash writer
  bool locked = false;
  for (int spin = 0; spin < 10000; ++spin) {
    if (!g.crumbLock.test_and_set(std::memory_order_acquire)) {
      locked = true;
      break;
    }
  }
  w.putStr("breadcrumbs:\n");
  const uint32_t total = g.crumbWrite;
  const uint32_t count = total < kBreadcrumbCount ? total : kBreadcrumbCount;
  const uint32_t start = total - count;
  bool any = false;
  for (uint32_t i = 0; i < count; ++i) {
    const auto &slot = g.crumbs[(start + i) % kBreadcrumbCount];
    if (slot.text[0] == '\0') continue;
    any = true;
    char ts[32];
    formatUtcFromMs(slot.utcMs, ts);
    w.putStr("  ");
    w.putStr(ts);
    w.putChar(' ');
    w.putStr(slot.text);
    w.putChar('\n');
  }
  if (!any) w.putStr("  (none)\n");
  if (locked) g.crumbLock.clear(std::memory_order_release);
}

void writeReportHeader(BufWriter &w, const char *utcBuf, int64_t nowMs, const char *faultKind,
                       const char *faultDetail) {
  w.putStr("session=");
  w.putStr(g.sessionId);
  w.putStr("\nutc=");
  w.putStr(utcBuf);
  w.putStr("\nversion=");
  w.putStr(g.version);
  w.putStr(" | os=");
  w.putStr(g.osInfo);
  w.putStr(" | qt=");
  w.putStr(g.qtVersion);
  w.putStr(" | arch=");
  w.putStr(g.arch);
  w.putStr(" | graphics=");
  w.putStr(g.graphics);
  w.putStr("\npid=");
  w.putDec(g.pid);
  w.putStr(" | thread=");
  const uint64_t tid = currentThreadIdCrashSafe();
  w.putDec(tid);
  w.putStr(tid == g.mainThreadId ? " (main)" : " (worker)");
  w.putStr(" | uptime=");
  const int64_t uptimeSec = g.sessionStartMs > 0 && nowMs >= g.sessionStartMs
                                ? (nowMs - g.sessionStartMs) / 1000
                                : 0;
  w.putSigned(uptimeSec);
  w.putStr("s\nfault=");
  w.putStr(faultKind);
  if (faultDetail && faultDetail[0] != '\0') {
    w.putStr(" | ");
    w.putStr(faultDetail);
  }
  w.putChar('\n');
}

void buildErrorLogLine(char *out, size_t cap, const char *utc, const char *component,
                       const char *faultKind, const char *faultModule, const char *faultDetail) {
  BufWriter w{out, cap};
  w.putStr(utc);
  w.putChar(' ');
  w.putStr(g.version);
  w.putStr(" | ");
  w.putStr(component && component[0] ? component : "crash");
  w.putStr(" | ");
  w.putStr(faultKind);
  if (faultModule && faultModule[0]) {
    w.putStr(" in ");
    w.putStr(faultModule);
  }
  if (faultDetail && faultDetail[0]) {
    w.putStr(" (");
    // keep appended error log row single-line and compact
    size_t added = 0;
    for (const char *p = faultDetail; *p && added < 160; ++p) {
      const char c = (*p == '\n' || *p == '\r' || *p == '\t') ? ' ' : *p;
      if (static_cast<unsigned char>(c) >= 0x20) {
        w.putChar(c);
        ++added;
      }
    }
    w.putChar(')');
  }
  w.putChar('\n');
}

#ifdef Q_OS_WIN

void writeFileWin(const wchar_t *path, const char *data, size_t len, bool append) {
  if (!path || path[0] == L'\0' || !data || len == 0) return;
  const DWORD access = append ? FILE_APPEND_DATA : GENERIC_WRITE;
  const DWORD disp = append ? OPEN_ALWAYS : CREATE_ALWAYS;
  HANDLE h = CreateFileW(path, access, FILE_SHARE_READ | FILE_SHARE_WRITE, nullptr, disp,
                         FILE_ATTRIBUTE_NORMAL, nullptr);
  if (h == INVALID_HANDLE_VALUE) return;
  DWORD written = 0;
  WriteFile(h, data, DWORD(len), &written, nullptr);
  FlushFileBuffers(h);
  CloseHandle(h);
}

const char *sehCodeName(DWORD code) {
  switch (code) {
    case EXCEPTION_ACCESS_VIOLATION: return "ACCESS_VIOLATION";
    case EXCEPTION_ARRAY_BOUNDS_EXCEEDED: return "ARRAY_BOUNDS_EXCEEDED";
    case EXCEPTION_DATATYPE_MISALIGNMENT: return "DATATYPE_MISALIGNMENT";
    case EXCEPTION_FLT_DIVIDE_BY_ZERO: return "FLT_DIVIDE_BY_ZERO";
    case EXCEPTION_FLT_INVALID_OPERATION: return "FLT_INVALID_OPERATION";
    case EXCEPTION_FLT_OVERFLOW: return "FLT_OVERFLOW";
    case EXCEPTION_ILLEGAL_INSTRUCTION: return "ILLEGAL_INSTRUCTION";
    case EXCEPTION_IN_PAGE_ERROR: return "IN_PAGE_ERROR";
    case EXCEPTION_INT_DIVIDE_BY_ZERO: return "INT_DIVIDE_BY_ZERO";
    case EXCEPTION_INT_OVERFLOW: return "INT_OVERFLOW";
    case EXCEPTION_PRIV_INSTRUCTION: return "PRIV_INSTRUCTION";
    case EXCEPTION_STACK_OVERFLOW: return "STACK_OVERFLOW";
    case 0xE06D7363u: return "MSVC_CPP_EXCEPTION";
    case 0x20474343u: return "GCC_CPP_EXCEPTION";
    case 0xC0000374u: return "STATUS_HEAP_CORRUPTION";
    case 0xC0000409u: return "STATUS_STACK_BUFFER_OVERRUN";
    default: return "EXCEPTION";
  }
}

// resolve module basename + rva offset so even stripped binaries give exact crash offsets without leaking paths
bool formatWinModuleOffset(uintptr_t addr, char *out, size_t cap) {
  HMODULE mod = nullptr;
  if (!GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS |
                              GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                          reinterpret_cast<LPCWSTR>(addr), &mod) ||
      !mod) {
    BufWriter w{out, cap};
    w.putStr("0x");
    w.putHex(uint64_t(addr), 16);
    return false;
  }
  wchar_t full[MAX_PATH]{};
  const DWORD n = GetModuleFileNameW(mod, full, MAX_PATH);
  const wchar_t *base = full;
  for (DWORD i = 0; i < n; ++i) {
    if (full[i] == L'\\' || full[i] == L'/') base = full + i + 1;
  }
  BufWriter w{out, cap};
  for (const wchar_t *p = base; *p; ++p) {
    const wchar_t c = *p;
    w.putChar((c >= 0x20 && c < 0x7F) ? char(c) : '?');
  }
  w.putStr("+0x");
  w.putHex(uint64_t(addr - reinterpret_cast<uintptr_t>(mod)));
  return true;
}

struct DbgHelpApi {
  HMODULE lib = nullptr;
  using SymSetOptionsFn = DWORD(WINAPI *)(DWORD);
  using SymInitializeFn = BOOL(WINAPI *)(HANDLE, PCSTR, BOOL);
  using SymCleanupFn = BOOL(WINAPI *)(HANDLE);
  using StackWalk64Fn = BOOL(WINAPI *)(DWORD, HANDLE, HANDLE, LPSTACKFRAME64, PVOID,
                                       PREAD_PROCESS_MEMORY_ROUTINE64,
                                       PFUNCTION_TABLE_ACCESS_ROUTINE64,
                                       PGET_MODULE_BASE_ROUTINE64,
                                       PTRANSLATE_ADDRESS_ROUTINE64);
  using SymFunctionTableAccess64Fn = PVOID(WINAPI *)(HANDLE, DWORD64);
  using SymGetModuleBase64Fn = DWORD64(WINAPI *)(HANDLE, DWORD64);
  using SymFromAddrFn = BOOL(WINAPI *)(HANDLE, DWORD64, PDWORD64, PSYMBOL_INFO);
  using MiniDumpWriteDumpFn = BOOL(WINAPI *)(HANDLE, DWORD, HANDLE, MINIDUMP_TYPE,
                                             PMINIDUMP_EXCEPTION_INFORMATION,
                                             PMINIDUMP_USER_STREAM_INFORMATION,
                                             PMINIDUMP_CALLBACK_INFORMATION);

  SymSetOptionsFn symSetOptions = nullptr;
  SymInitializeFn symInitialize = nullptr;
  SymCleanupFn symCleanup = nullptr;
  StackWalk64Fn stackWalk64 = nullptr;
  SymFunctionTableAccess64Fn symFuncTable = nullptr;
  SymGetModuleBase64Fn symModBase = nullptr;
  SymFromAddrFn symFromAddr = nullptr;
  MiniDumpWriteDumpFn miniDumpWriteDump = nullptr;
  bool symReady = false;

  template <typename Fn>
  static Fn loadProc(HMODULE mod, const char *name) {
    // go through void* so mingw gcc does not emit -Wcast-function-type on FARPROC
    return reinterpret_cast<Fn>(reinterpret_cast<void *>(GetProcAddress(mod, name)));
  }

  void load() {
    // load dbghelp only at crash time so normal runtime keeps zero extra dlls or ram
    lib = LoadLibraryW(L"dbghelp.dll");
    if (!lib) return;
    symSetOptions = loadProc<SymSetOptionsFn>(lib, "SymSetOptions");
    symInitialize = loadProc<SymInitializeFn>(lib, "SymInitialize");
    symCleanup = loadProc<SymCleanupFn>(lib, "SymCleanup");
    stackWalk64 = loadProc<StackWalk64Fn>(lib, "StackWalk64");
    symFuncTable = loadProc<SymFunctionTableAccess64Fn>(lib, "SymFunctionTableAccess64");
    symModBase = loadProc<SymGetModuleBase64Fn>(lib, "SymGetModuleBase64");
    symFromAddr = loadProc<SymFromAddrFn>(lib, "SymFromAddr");
    miniDumpWriteDump = loadProc<MiniDumpWriteDumpFn>(lib, "MiniDumpWriteDump");
    if (symSetOptions && symInitialize) {
      symSetOptions(SYMOPT_UNDNAME | SYMOPT_DEFERRED_LOADS);
      symReady = symInitialize(GetCurrentProcess(), nullptr, TRUE) != FALSE;
    }
  }

  void unload() {
    if (symReady && symCleanup) symCleanup(GetCurrentProcess());
    if (lib) FreeLibrary(lib);
    lib = nullptr;
    symReady = false;
  }
};

void formatWinFrame(BufWriter &w, int idx, uintptr_t pc, DbgHelpApi &dbg, char *firstFrameOut,
                    size_t firstFrameCap) {
  char modBuf[128]{};
  formatWinModuleOffset(pc, modBuf, sizeof(modBuf));
  w.putStr("  #");
  w.putPad2(idx);
  w.putChar(' ');
  w.putStr(modBuf);
  if (firstFrameOut && firstFrameOut[0] == '\0') copyCstr(firstFrameOut, firstFrameCap, modBuf);

  if (dbg.symReady && dbg.symFromAddr) {
    alignas(8) unsigned char symStorage[sizeof(SYMBOL_INFO) + 256]{};
    auto *sym = reinterpret_cast<SYMBOL_INFO *>(symStorage);
    sym->SizeOfStruct = sizeof(SYMBOL_INFO);
    sym->MaxNameLen = 255;
    DWORD64 disp = 0;
    if (dbg.symFromAddr(GetCurrentProcess(), DWORD64(pc), &disp, sym) && sym->Name[0] != '\0') {
      w.putStr(" (");
      w.putStr(sym->Name);
      w.putStr("+0x");
      w.putHex(uint64_t(disp));
      w.putChar(')');
    }
  }
  w.putChar('\n');
}

void writeWinBacktrace(BufWriter &w, CONTEXT *ctx, DbgHelpApi &dbg, char *firstFrameOut,
                       size_t firstFrameCap) {
  w.putStr("stack:\n");
  int written = 0;
#if defined(_M_X64) || defined(__x86_64__)
  if (ctx && dbg.stackWalk64 && dbg.symFuncTable && dbg.symModBase) {
    CONTEXT copy = *ctx;
    STACKFRAME64 sf{};
    sf.AddrPC.Offset = copy.Rip;
    sf.AddrPC.Mode = AddrModeFlat;
    sf.AddrFrame.Offset = copy.Rbp;
    sf.AddrFrame.Mode = AddrModeFlat;
    sf.AddrStack.Offset = copy.Rsp;
    sf.AddrStack.Mode = AddrModeFlat;
    HANDLE proc = GetCurrentProcess();
    HANDLE thread = GetCurrentThread();
    for (int i = 0; i < 32; ++i) {
      if (!dbg.stackWalk64(IMAGE_FILE_MACHINE_AMD64, proc, thread, &sf, &copy, nullptr,
                           dbg.symFuncTable, dbg.symModBase, nullptr)) {
        break;
      }
      if (sf.AddrPC.Offset == 0) break;
      formatWinFrame(w, written++, uintptr_t(sf.AddrPC.Offset), dbg, firstFrameOut, firstFrameCap);
    }
  }
#else
  (void)ctx;
#endif
  if (written == 0) {
    void *frames[32]{};
    const USHORT captured = CaptureStackBackTrace(0, 32, frames, nullptr);
    for (USHORT i = 0; i < captured; ++i) {
      if (!frames[i]) break;
      formatWinFrame(w, written++, reinterpret_cast<uintptr_t>(frames[i]), dbg, firstFrameOut,
                     firstFrameCap);
    }
  }
  if (written == 0) w.putStr("  (unavailable)\n");
}

void writeWinMiniDump(EXCEPTION_POINTERS *ep, DbgHelpApi &dbg) {
  if (!ep || !dbg.miniDumpWriteDump || g.dumpPathW[0] == L'\0') return;
  HANDLE h = CreateFileW(g.dumpPathW, GENERIC_WRITE, FILE_SHARE_READ, nullptr, CREATE_ALWAYS,
                         FILE_ATTRIBUTE_NORMAL, nullptr);
  if (h == INVALID_HANDLE_VALUE) return;
  MINIDUMP_EXCEPTION_INFORMATION mei{};
  mei.ThreadId = GetCurrentThreadId();
  mei.ExceptionPointers = ep;
  mei.ClientPointers = FALSE;
  // keep minidump compact with stacks and modules only, never dumping full user heap memory
  dbg.miniDumpWriteDump(GetCurrentProcess(), GetCurrentProcessId(), h, MiniDumpWithThreadInfo, &mei,
                        nullptr, nullptr);
  CloseHandle(h);
}

void writeCrashReportWin(const char *component, const char *faultKind, const char *faultDetail,
                         EXCEPTION_POINTERS *ep) {
  if (g.crashPathW[0] == L'\0') return;
  const int64_t nowMs = currentUtcMsCrashSafe();
  char utc[32]{};
  formatUtcFromMs(nowMs, utc);

  static char reportBuf[kReportCap];
  BufWriter w{reportBuf, sizeof(reportBuf)};
  writeReportHeader(w, utc, nowMs, faultKind, faultDetail);

  char faultModule[128]{};
  if (ep && ep->ExceptionRecord) {
    const auto *er = ep->ExceptionRecord;
    const uintptr_t addr = reinterpret_cast<uintptr_t>(er->ExceptionAddress);
    formatWinModuleOffset(addr, faultModule, sizeof(faultModule));
    w.putStr("module=");
    w.putStr(faultModule);
    w.putChar('\n');
  }
#if defined(_M_X64) || defined(__x86_64__)
  if (ep && ep->ContextRecord) {
    const auto *c = ep->ContextRecord;
    w.putStr("regs: rip=0x"); w.putHex(c->Rip, 16);
    w.putStr(" rsp=0x"); w.putHex(c->Rsp, 16);
    w.putStr(" rbp=0x"); w.putHex(c->Rbp, 16);
    w.putStr(" rax=0x"); w.putHex(c->Rax, 16);
    w.putStr(" rcx=0x"); w.putHex(c->Rcx, 16);
    w.putStr(" rdx=0x"); w.putHex(c->Rdx, 16);
    w.putStr(" rbx=0x"); w.putHex(c->Rbx, 16);
    w.putStr(" rsi=0x"); w.putHex(c->Rsi, 16);
    w.putStr(" rdi=0x"); w.putHex(c->Rdi, 16);
    w.putChar('\n');
  }
#endif

  DbgHelpApi dbg;
  dbg.load();
  char topFrame[128]{};
  writeWinBacktrace(w, ep ? ep->ContextRecord : nullptr, dbg, topFrame, sizeof(topFrame));
  writeBreadcrumbsToReport(w);
  writeFileWin(g.crashPathW, reportBuf, w.len, false);

  if (ep) writeWinMiniDump(ep, dbg);
  dbg.unload();

  char row[512]{};
  buildErrorLogLine(row, sizeof(row), utc, component, faultKind,
                    faultModule[0] ? faultModule : topFrame, faultDetail);
  writeFileWin(g.errorLogPathW, row, std::strlen(row), true);
}

LONG WINAPI sehFilter(EXCEPTION_POINTERS *ep) {
  if (g.handling.test_and_set(std::memory_order_acq_rel)) {
    return g.prevSehFilter ? g.prevSehFilter(ep) : EXCEPTION_CONTINUE_SEARCH;
  }
  char kind[96]{};
  char detail[160]{};
  if (ep && ep->ExceptionRecord) {
    const auto *er = ep->ExceptionRecord;
    BufWriter kw{kind, sizeof(kind)};
    kw.putStr("SEH 0x");
    kw.putHex(er->ExceptionCode, 8);
    kw.putChar(' ');
    kw.putStr(sehCodeName(er->ExceptionCode));
    if ((er->ExceptionCode == EXCEPTION_ACCESS_VIOLATION || er->ExceptionCode == EXCEPTION_IN_PAGE_ERROR) &&
        er->NumberParameters >= 2) {
      BufWriter dw{detail, sizeof(detail)};
      const ULONG_PTR op = er->ExceptionInformation[0];
      dw.putStr(op == 0 ? "read" : op == 1 ? "write" : op == 8 ? "exec" : "access");
      dw.putStr(" 0x");
      dw.putHex(uint64_t(er->ExceptionInformation[1]), 16);
    }
  } else {
    copyCstr(kind, sizeof(kind), "SEH UNKNOWN");
  }
  writeCrashReportWin("crash", kind, detail, ep);
  return g.prevSehFilter ? g.prevSehFilter(ep) : EXCEPTION_CONTINUE_SEARCH;
}

void purecallHandler() {
  if (!g.handling.test_and_set(std::memory_order_acq_rel))
    writeCrashReportWin("crash", "pure virtual function call", "", nullptr);
  std::abort();
}

void invalidParamHandler(const wchar_t *, const wchar_t *, const wchar_t *, unsigned int, uintptr_t) {
  if (!g.handling.test_and_set(std::memory_order_acq_rel))
    writeCrashReportWin("crash", "CRT invalid parameter", "", nullptr);
  std::abort();
}

void winSignalHandler(int sig) {
  if (!g.handling.test_and_set(std::memory_order_acq_rel)) {
    const char *name = sig == SIGABRT ? "SIGABRT"
                     : sig == SIGSEGV ? "SIGSEGV"
                     : sig == SIGILL  ? "SIGILL"
                     : sig == SIGFPE  ? "SIGFPE"
                                      : "SIGNAL";
    writeCrashReportWin("crash", name, "process aborted or faulted", nullptr);
  }
  std::signal(sig, SIG_DFL);
  std::raise(sig);
}

#elif defined(Q_OS_LINUX)

void writeFilePosix(const char *path, const char *data, size_t len, bool append) {
  if (!path || path[0] == '\0' || !data || len == 0) return;
  const int flags = O_WRONLY | O_CREAT | (append ? O_APPEND : O_TRUNC);
  const int fd = open(path, flags, 0600);
  if (fd < 0) return;
  size_t off = 0;
  while (off < len) {
    const ssize_t n = write(fd, data + off, len - off);
    if (n <= 0) break;
    off += size_t(n);
  }
  close(fd);
}

const char *posixSignalName(int sig) {
  switch (sig) {
    case SIGSEGV: return "SIGSEGV";
    case SIGABRT: return "SIGABRT";
    case SIGBUS: return "SIGBUS";
    case SIGILL: return "SIGILL";
    case SIGFPE: return "SIGFPE";
    default: return "SIGNAL";
  }
}

void writePosixBacktrace(BufWriter &w, char *firstFrameOut, size_t firstFrameCap) {
  w.putStr("stack:\n");
  void *frames[32]{};
  const int count = backtrace(frames, 32);
  if (count <= 0) {
    w.putStr("  (unavailable)\n");
    return;
  }
  for (int i = 0; i < count; ++i) {
    const uintptr_t pc = reinterpret_cast<uintptr_t>(frames[i]);
    Dl_info info{};
    char modBuf[128]{};
    BufWriter mw{modBuf, sizeof(modBuf)};
    if (dladdr(frames[i], &info) && info.dli_fname) {
      const char *base = info.dli_fname;
      for (const char *p = info.dli_fname; *p; ++p)
        if (*p == '/') base = p + 1;
      mw.putStr(base);
      mw.putStr("+0x");
      mw.putHex(uint64_t(pc - reinterpret_cast<uintptr_t>(info.dli_fbase)));
    } else {
      mw.putStr("0x");
      mw.putHex(uint64_t(pc), 16);
    }
    if (firstFrameOut && firstFrameOut[0] == '\0') copyCstr(firstFrameOut, firstFrameCap, modBuf);
    w.putStr("  #");
    w.putPad2(i);
    w.putChar(' ');
    w.putStr(modBuf);
    if (info.dli_sname && info.dli_sname[0]) {
      w.putStr(" (");
      w.putStr(info.dli_sname);
      w.putStr("+0x");
      w.putHex(uint64_t(pc - reinterpret_cast<uintptr_t>(info.dli_saddr)));
      w.putChar(')');
    }
    w.putChar('\n');
  }
}

void writeCrashReportPosix(const char *component, const char *faultKind, const char *faultDetail) {
  if (g.crashPath[0] == '\0') return;
  const int64_t nowMs = currentUtcMsCrashSafe();
  char utc[32]{};
  formatUtcFromMs(nowMs, utc);

  static char reportBuf[kReportCap];
  BufWriter w{reportBuf, sizeof(reportBuf)};
  writeReportHeader(w, utc, nowMs, faultKind, faultDetail);

  char topFrame[128]{};
  writePosixBacktrace(w, topFrame, sizeof(topFrame));
  writeBreadcrumbsToReport(w);
  writeFilePosix(g.crashPath, reportBuf, w.len, false);

  char row[512]{};
  buildErrorLogLine(row, sizeof(row), utc, component, faultKind, topFrame, faultDetail);
  writeFilePosix(g.errorLogPath, row, std::strlen(row), true);
}

void posixSignalHandler(int sig, siginfo_t *info, void *) {
  if (!g.handling.test_and_set(std::memory_order_acq_rel)) {
    char detail[96]{};
    if (info && (sig == SIGSEGV || sig == SIGBUS || sig == SIGILL || sig == SIGFPE)) {
      BufWriter dw{detail, sizeof(detail)};
      dw.putStr("addr 0x");
      dw.putHex(uint64_t(reinterpret_cast<uintptr_t>(info->si_addr)), 16);
      dw.putStr(" code=");
      dw.putSigned(info->si_code);
    }
    writeCrashReportPosix("crash", posixSignalName(sig), detail);
  }
  std::signal(sig, SIG_DFL);
  std::raise(sig);
}

#endif

void terminateHandler() {
  if (!g.handling.test_and_set(std::memory_order_acq_rel)) {
    char detail[200]{};
    if (auto ep = std::current_exception()) {
      try {
        std::rethrow_exception(ep);
      } catch (const std::exception &e) {
        copyCstr(detail, sizeof(detail), e.what());
      } catch (...) {
        copyCstr(detail, sizeof(detail), "unknown C++ exception");
      }
    } else {
      copyCstr(detail, sizeof(detail), "terminate called without active exception");
    }
#ifdef Q_OS_WIN
    writeCrashReportWin("crash", "std::terminate", detail, nullptr);
#elif defined(Q_OS_LINUX)
    writeCrashReportPosix("crash", "std::terminate", detail);
#endif
  }
  std::abort();
}

QString parseField(const QString &text, const QString &key) {
  const QString prefix = key + "=";
  for (const auto &line : text.split('\n')) {
    if (line.startsWith(prefix)) return line.mid(prefix.size()).trimmed();
  }
  return {};
}

} // namespace

void install(const QString &dataDir, const QString &graphicsBackend) {
  if (dataDir.isEmpty()) return;
  g.dataDir = dataDir;
  g.crashPathQ = dataDir + "/crash-last.log";
  g.dumpPathQ = dataDir + "/crash-last.dmp";
  g.sessionPathQ = dataDir + "/session.active";

  const QString errorLogQ = dataDir + "/errors.log";
  copyCstr(g.version, sizeof(g.version), SILLYPLAYER_VERSION);
  copyCstr(g.qtVersion, sizeof(g.qtVersion), qVersion());
  const QByteArray osBytes = QSysInfo::prettyProductName().toUtf8();
  copyCstr(g.osInfo, sizeof(g.osInfo), osBytes.constData());
  const QByteArray archBytes = QSysInfo::currentCpuArchitecture().toUtf8();
  copyCstr(g.arch, sizeof(g.arch), archBytes.constData());
  const QByteArray gfxBytes = graphicsBackend.toUtf8();
  copyCstr(g.graphics, sizeof(g.graphics), gfxBytes.isEmpty() ? "Software" : gfxBytes.constData());

  const QByteArray sid = QUuid::createUuid().toString(QUuid::WithoutBraces).left(16).toLatin1();
  copyCstr(g.sessionId, sizeof(g.sessionId), sid.constData());
  g.sessionStartMs = QDateTime::currentMSecsSinceEpoch();
  formatUtcFromMs(g.sessionStartMs, g.sessionStartUtc);
  g.pid = uint64_t(QCoreApplication::applicationPid());
  g.mainThreadId = currentThreadIdCrashSafe();

#ifdef Q_OS_WIN
  auto copyWide = [](wchar_t *dst, size_t cap, const QString &src) {
    const std::wstring w = QDir::toNativeSeparators(src).toStdWString();
    const size_t n = std::min(cap - 1, w.size());
    std::memcpy(dst, w.data(), n * sizeof(wchar_t));
    dst[n] = L'\0';
  };
  copyWide(g.crashPathW, kPathCap, g.crashPathQ);
  copyWide(g.dumpPathW, kPathCap, g.dumpPathQ);
  copyWide(g.errorLogPathW, kPathCap, errorLogQ);

  if (!g.installed.exchange(true)) {
    // reserve extra stack so stack-overflow faults still have room to write crash-last.log
    ULONG guarantee = 64 * 1024;
    SetThreadStackGuarantee(&guarantee);
    g.prevSehFilter = SetUnhandledExceptionFilter(&sehFilter);
    _set_purecall_handler(&purecallHandler);
    _set_invalid_parameter_handler(&invalidParamHandler);
    std::set_terminate(&terminateHandler);
    std::signal(SIGABRT, &winSignalHandler);
    std::signal(SIGSEGV, &winSignalHandler);
    std::signal(SIGILL, &winSignalHandler);
    std::signal(SIGFPE, &winSignalHandler);
  }
#elif defined(Q_OS_LINUX)
  copyCstr(g.crashPath, kPathCap, g.crashPathQ.toUtf8().constData());
  copyCstr(g.errorLogPath, kPathCap, errorLogQ.toUtf8().constData());

  if (!g.installed.exchange(true)) {
    stack_t ss{};
    ss.ss_sp = gAltStack;
    ss.ss_size = sizeof(gAltStack);
    ss.ss_flags = 0;
    sigaltstack(&ss, nullptr);

    struct sigaction sa{};
    sa.sa_sigaction = &posixSignalHandler;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK | SA_RESETHAND;
    for (int sig : {SIGSEGV, SIGABRT, SIGBUS, SIGILL, SIGFPE})
      sigaction(sig, &sa, nullptr);
    std::set_terminate(&terminateHandler);
  }
#endif
}

void beginSession(ErrorLog *errorLog, const QString &graphicsBackend) {
  if (!graphicsBackend.isEmpty())
    copyCstr(g.graphics, sizeof(g.graphics), graphicsBackend.toUtf8().constData());
  if (g.sessionPathQ.isEmpty()) return;

  const QDateTime now = QDateTime::currentDateTimeUtc();
  cleanOldArtifacts(now);

  // check whether the previous session left an active marker behind (crash, abort, or hard kill)
  QFile prevFile(g.sessionPathQ);
  if (prevFile.exists() && prevFile.open(QIODevice::ReadOnly)) {
    const QString prevText = QString::fromUtf8(prevFile.read(4096));
    prevFile.close();
    const QString prevSession = parseField(prevText, "session");
    const QString prevVersion = parseField(prevText, "version");
    const QString prevStarted = parseField(prevText, "started");
    const QString prevGraphics = parseField(prevText, "graphics");

    QString crashText;
    QFile cf(g.crashPathQ);
    if (cf.exists() && cf.open(QIODevice::ReadOnly)) {
      crashText = QString::fromUtf8(cf.read(kReportCap));
      cf.close();
    }
    const bool matchedCrash = !prevSession.isEmpty() && parseField(crashText, "session") == prevSession;
    if (errorLog) {
      if (matchedCrash) {
        const QString fault = parseField(crashText, "fault");
        const QString mod = parseField(crashText, "module");
        const QString summary = mod.isEmpty() ? fault : (fault + " in " + mod);
        if (!summary.isEmpty()) errorLog->record("crash.prev", summary, now);
      } else {
        errorLog->record(
            "session",
            QString("previous session ended unexpectedly (ver=%1, graphics=%2, started=%3)")
                .arg(prevVersion.isEmpty() ? "unknown" : prevVersion,
                     prevGraphics.isEmpty() ? "unknown" : prevGraphics,
                     prevStarted.isEmpty() ? "unknown" : prevStarted),
            now);
      }
    }
  }

  QSaveFile active(g.sessionPathQ);
  if (active.open(QIODevice::WriteOnly)) {
    const QByteArray body = QString("session=%1\nversion=%2\nstarted=%3\npid=%4\ngraphics=%5\n")
                                .arg(QString::fromLatin1(g.sessionId),
                                     QString::fromLatin1(g.version),
                                     QString::fromLatin1(g.sessionStartUtc))
                                .arg(g.pid)
                                .arg(QString::fromLatin1(g.graphics))
                                .toUtf8();
    if (active.write(body) == body.size()) active.commit();
  }
}

void endSession() {
  if (!g.sessionPathQ.isEmpty()) QFile::remove(g.sessionPathQ);
}

void breadcrumb(const char *tag, const QString &detail) {
  const QString safe = ErrorLog::sanitize(detail);
  QByteArray line;
  if (tag && tag[0] != '\0') {
    line.append(tag);
    if (!safe.isEmpty()) line.append(": ");
  }
  line.append(safe.left(128).toUtf8());

  const int64_t nowMs = QDateTime::currentMSecsSinceEpoch();
  while (g.crumbLock.test_and_set(std::memory_order_acquire)) {}
  auto &slot = g.crumbs[g.crumbWrite % kBreadcrumbCount];
  slot.utcMs = nowMs;
  copyCstr(slot.text, kBreadcrumbLen, line.constData());
  ++g.crumbWrite;
  g.crumbLock.clear(std::memory_order_release);
}

QStringList recentBreadcrumbs() {
  QStringList out;
  while (g.crumbLock.test_and_set(std::memory_order_acquire)) {}
  const uint32_t total = g.crumbWrite;
  const uint32_t count = total < kBreadcrumbCount ? total : kBreadcrumbCount;
  const uint32_t start = total - count;
  for (uint32_t i = 0; i < count; ++i) {
    const auto &slot = g.crumbs[(start + i) % kBreadcrumbCount];
    if (slot.text[0] == '\0') continue;
    char ts[32];
    formatUtcFromMs(slot.utcMs, ts);
    out << (QString::fromLatin1(ts) + " " + QString::fromUtf8(slot.text));
  }
  g.crumbLock.clear(std::memory_order_release);
  return out;
}

void recordFatal(const QString &component, const QString &detail) {
  const QByteArray comp = component.toUtf8();
  const QByteArray safe = ErrorLog::sanitize(detail).toUtf8();
  if (g.handling.test_and_set(std::memory_order_acq_rel)) return;
#ifdef Q_OS_WIN
  writeCrashReportWin(comp.isEmpty() ? "fatal" : comp.constData(),
                      comp.isEmpty() ? "fatal" : comp.constData(),
                      safe.constData(), nullptr);
#elif defined(Q_OS_LINUX)
  writeCrashReportPosix(comp.isEmpty() ? "fatal" : comp.constData(),
                        comp.isEmpty() ? "fatal" : comp.constData(),
                        safe.constData());
#else
  (void)comp;
  (void)safe;
#endif
  // allow subsequent distinct fatal calls in unit tests or non-aborting startup errors
  g.handling.clear(std::memory_order_release);
}

QString readLastCrashReport(const QDateTime &now) {
  if (g.crashPathQ.isEmpty()) return {};
  QFile f(g.crashPathQ);
  if (!f.exists() || !f.open(QIODevice::ReadOnly)) return {};
  const QString text = QString::fromUtf8(f.read(kReportCap)).trimmed();
  if (text.isEmpty()) return {};
  const QDateTime ts = QDateTime::fromString(parseField(text, "utc"), Qt::ISODateWithMs);
  if (ts.isValid() && (ts < now.addDays(-kRetentionDays) || ts > now.addSecs(300))) return {};
  return text;
}

QString crashDumpSummary(const QDateTime &now) {
  if (g.dumpPathQ.isEmpty()) return {};
  const QFileInfo fi(g.dumpPathQ);
  if (!fi.exists() || !fi.isFile()) return {};
  if (fi.lastModified().toUTC() < now.addDays(-kRetentionDays)) return {};
  return QString("crash-last.dmp (%1 KiB, %2)")
      .arg(qMax<qint64>(1, (fi.size() + 1023) / 1024))
      .arg(fi.lastModified().toUTC().toString(Qt::ISODate));
}

void cleanOldArtifacts(const QDateTime &now) {
  const QDateTime cutoff = now.addDays(-kRetentionDays);
  if (!g.crashPathQ.isEmpty()) {
    const QFileInfo fi(g.crashPathQ);
    if (fi.exists() && fi.lastModified().toUTC() < cutoff) QFile::remove(g.crashPathQ);
  }
  if (!g.dumpPathQ.isEmpty()) {
    const QFileInfo fi(g.dumpPathQ);
    if (fi.exists() && fi.lastModified().toUTC() < cutoff) QFile::remove(g.dumpPathQ);
  }
}

} // namespace CrashHandler
