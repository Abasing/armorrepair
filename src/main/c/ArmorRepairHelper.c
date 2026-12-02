/*
 * ArmorRepairHelper - native input bridge for the ArmorRepair Forge 1.8.9 mod.
 * Version 3.0.0 (protocol v3)
 *
 * ARCHITECTURE (modeled after the Abaser mod/exe split):
 *   The Minecraft mod does NOT inject packets or fake player input itself.
 *   It carries this helper inside its jar, unpacks it to a temp directory and
 *   runs it as an OWNED background process for the lifetime of the game.
 *   The helper performs every game-visible input at the OS/window level by
 *   posting real window messages (WM_KEYDOWN / WM_CHAR / WM_MOUSEMOVE /
 *   WM_LBUTTONDOWN...) into the Minecraft window - the exact messages the
 *   vanilla client generates for physical keys. The vanilla client code then
 *   builds and sends its own packets, transaction ids included.
 *
 * LIFECYCLE (the helper must never outlive Minecraft):
 *   - argv[1] is the Minecraft JVM process id; a watcher thread waits on the
 *     process handle and exits as soon as it is gone.
 *   - stdin/stdout are pipes to the JVM: when the JVM dies the pipes close,
 *     fgets() returns EOF and the helper exits.
 *   - the mod sends QUIT / destroys the process on its own shutdown hook.
 *
 * PROTOCOL: one command per line on stdin, one response line on stdout.
 *   HELLO                    -> OK <version>   (caches the MC window + DPI)
 *   PING                     -> PONG
 *   WINRECT                  -> OK <x> <y> <w> <h> <minimized>  (client rect)
 *   MHOVER <x> <y>           -> OK              (WM_MOUSEMOVE, client coords)
 *   MCLICK <L|R|M> [x y]     -> OK              (hover + button down/up)
 *   MKEY <vk> [holdMs]       -> OK              (WM_KEYDOWN + WM_KEYUP)
 *   MKEYDOWN <vk>            -> OK
 *   MKEYUP <vk>              -> OK
 *   MCHAR <text...>          -> OK              (WM_CHAR per character)
 *   SLEEP <ms>               -> OK
 *   QUIT                     -> OK, then exit 0
 *
 * SAFETY: input goes ONLY to the Minecraft window (found by parent pid +
 * window class "LWJGL"). Nothing is ever typed or clicked into any other
 * application, the mouse cursor is never moved globally and the window does
 * not even need to be focused (PostMessage delivers to the window queue).
 * The Minecraft window is re-discovered automatically if it is recreated
 * (fullscreen toggle) or if a post fails.
 *
 * BUILD (real, Windows x64):
 *   x86_64-w64-mingw32-clang -O2 -Wall -Wextra -static \
 *       -o ArmorRepairHelper.exe ArmorRepairHelper.c -luser32
 * BUILD (mock, for protocol tests on Linux):
 *   cc -DHELPER_MOCK -O2 -o helper_mock ArmorRepairHelper.c
 */

#ifdef HELPER_MOCK
/* =================================================================== */
/* == Mock build: stubs the Win32 layer so the line protocol can be  == */
/* == tested on Linux. Posted messages go to stderr.                 == */
/* =================================================================== */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdarg.h>
#include <unistd.h>

typedef int BOOL;
typedef unsigned long DWORD;
typedef unsigned long UINT;
typedef unsigned long WPARAM;
typedef long LPARAM;
typedef void *HWND;
#define TRUE 1
#define FALSE 0

#define WM_MOUSEMOVE   512u
#define WM_LBUTTONDOWN 513u
#define WM_LBUTTONUP   514u
#define WM_RBUTTONDOWN 516u
#define WM_RBUTTONUP   517u
#define WM_MBUTTONDOWN 519u
#define WM_MBUTTONUP   520u
#define WM_KEYDOWN     256u
#define WM_KEYUP       257u
#define WM_CHAR        258u
#define MK_LBUTTON     0x0001ul
#define MK_RBUTTON     0x0002ul
#define MK_MBUTTON     0x0010ul

static const char *HELPER_VERSION_S = "3.0.0-mock";
static HWND g_hwnd = (HWND) 0x1234;
static DWORD g_parentPid = 4242;

static void out(const char *s) { printf("%s\n", s); fflush(stdout); }
static void outOk(const char *fmt, ...) {
    va_list ap; va_start(ap, fmt);
    vprintf(fmt, ap); printf("\n"); fflush(stdout);
    va_end(ap);
}
static void doSleep(DWORD ms) { usleep((useconds_t) ms * 1000); }

/* every posted message is logged to stderr for the protocol tests */
static BOOL postMsg(UINT msg, WPARAM wp, LPARAM lp) {
    if (g_hwnd == NULL) return FALSE;
    fprintf(stderr, "POST msg=%lu wp=%lu lp=%ld\n",
            (unsigned long) msg, (unsigned long) wp, (long) lp);
    return TRUE;
}
static BOOL hwndValid(void) { return g_hwnd != NULL; }
static BOOL findWindow(DWORD pid) { (void) pid; g_hwnd = (HWND) 0x1234; return TRUE; }
static BOOL winRect(int *x, int *y, int *w, int *h, int *mini) {
    if (!hwndValid()) return FALSE;
    *x = 100; *y = 50; *w = 854; *h = 480; *mini = 0; return TRUE;
}
static unsigned long vkToScan(unsigned long vk) {
    return vk >= 0x25u && vk <= 0x28u ? 0xE047u + (vk - 0x25u) : vk; /* arrows "extended" */
}
static BOOL isExtendedScan(unsigned long scan) { return (scan & 0xE000ul) != 0; }

#else /* ======================= real Win32 build ======================= */
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdarg.h>

#define HELPER_VERSION_S "3.0.0"

static DWORD g_parentPid = 0;
static HWND  g_hwnd = NULL;      /* the Minecraft window */
static BOOL  g_dpiMatched = FALSE;

static void out(const char *s) {
    fputs(s, stdout);
    fputc('\n', stdout);
    fflush(stdout);
}
static void outOk(const char *fmt, ...) {
    char buf[256];
    va_list ap;
    va_start(ap, fmt);
    _vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    out(buf);
}
static void doSleep(DWORD ms) { Sleep(ms); }

static BOOL hwndValid(void) {
    return g_hwnd != NULL && IsWindow(g_hwnd);
}

struct EnumCtx {
    DWORD pid;
    HWND best;          /* fallback: biggest client area of the pid */
    long bestArea;
    HWND lwjgl;         /* exact match: window class "LWJGL" */
};

static BOOL CALLBACK enumProc(HWND hwnd, LPARAM lp) {
    struct EnumCtx *ctx = (struct EnumCtx *) lp;
    DWORD pid = 0;
    GetWindowThreadProcessId(hwnd, &pid);
    if (pid != ctx->pid || !IsWindowVisible(hwnd)) return TRUE;

    char cls[64];
    GetClassNameA(hwnd, cls, sizeof(cls));
    if (strcmp(cls, "LWJGL") == 0 && ctx->lwjgl == NULL) {
        ctx->lwjgl = hwnd;
        return TRUE; /* exact hit - nothing else to collect */
    }

    /* fallback candidates: skip console / IME helper windows */
    if (strcmp(cls, "ConsoleWindowClass") == 0
            || strcmp(cls, "IME") == 0 || strcmp(cls, "MSCTFIME UI") == 0) {
        return TRUE;
    }
    RECT rc;
    if (!GetClientRect(hwnd, &rc)) return TRUE;
    long area = (long) (rc.right - rc.left) * (long) (rc.bottom - rc.top);
    if (area > ctx->bestArea) {
        ctx->bestArea = area;
        ctx->best = hwnd;
    }
    return TRUE;
}

/** Find the Minecraft window belonging to the parent JVM process. */
static BOOL findWindow(DWORD pid) {
    struct EnumCtx ctx;
    ZeroMemory(&ctx, sizeof(ctx));
    ctx.pid = pid;
    EnumWindows(enumProc, (LPARAM) &ctx);
    HWND found = ctx.lwjgl != NULL ? ctx.lwjgl : ctx.best;
    g_hwnd = found;
    return found != NULL;
}

static BOOL winRect(int *x, int *y, int *w, int *h, int *mini) {
    if (!hwndValid() && !findWindow(g_parentPid)) return FALSE;
    POINT pt;
    RECT rc;
    if (!GetClientRect(g_hwnd, &rc) || !ClientToScreen(g_hwnd, &pt)) return FALSE;
    *x = pt.x;
    *y = pt.y;
    *w = rc.right - rc.left;
    *h = rc.bottom - rc.top;
    if (*w <= 0 || *h <= 0) return FALSE;
    *mini = IsIconic(g_hwnd) ? 1 : 0;
    return TRUE;
}

/**
 * Post one message into the Minecraft window's queue. If the cached window
 * died (recreated by a fullscreen toggle), it is re-discovered once and the
 * post retried.
 */
static BOOL postMsg(UINT msg, WPARAM wParam, LPARAM lParam) {
    if (!hwndValid() && !findWindow(g_parentPid)) return FALSE;
    if (PostMessageW(g_hwnd, msg, wParam, lParam)) return TRUE;
    if (findWindow(g_parentPid) && PostMessageW(g_hwnd, msg, wParam, lParam)) return TRUE;
    return FALSE;
}

/** scancode for a virtual key, keeping the extended (0xE0) prefix. */
static unsigned long vkToScan(unsigned long vk) {
    return MapVirtualKeyW((UINT) vk, 4 /* MAPVK_VK_TO_VSC_EX */);
}
static BOOL isExtendedScan(unsigned long scan) {
    return (scan & 0xE000ul) != 0;
}

#endif /* HELPER_MOCK */

/* ------------------------------------------------------------ shared layer */

#define LINEBUF 8192

/**
 * lParam for a key message with a proper scancode. LWJGL2's window procedure
 * reads the scancode (bits 16-23) plus the extended flag (bit 24) to map the
 * virtual key to the LWJGL keycode - without a valid scancode the posted key
 * would arrive with keycode 0.
 */
static LPARAM keyLParam(unsigned long vk, int up) {
    unsigned long scan = vkToScan(vk);
    unsigned long lp = 1ul /* repeat count */
            | ((scan & 0xFFul) << 16);
    if (isExtendedScan(scan)) lp |= 0x01000000ul; /* extended key */
    if (up) lp |= 0xC0000000ul; /* bit30 previous state down, bit31 transition */
    return (LPARAM) lp;
}

static BOOL postKey(unsigned long vk, int up) {
    return postMsg(up ? WM_KEYUP : WM_KEYDOWN, (WPARAM) vk, keyLParam(vk, up));
}

static LPARAM mouseLParam(long x, long y) {
    return (LPARAM) ((y << 16) | (x & 0xFFFF));
}

#ifdef HELPER_MOCK
int main(void) {
#else
static DWORD WINAPI parentWatcher(LPVOID arg) {
    HANDLE h = (HANDLE) arg;
    WaitForSingleObject(h, INFINITE); /* signaled when the JVM exits */
    CloseHandle(h);
    ExitProcess(0);
    return 0;
}

int main(int argc, char **argv) {
    SetErrorMode(SEM_FAILCRITICALERRORS);

    if (argc > 1) g_parentPid = (DWORD) strtoul(argv[1], NULL, 10);

    if (g_parentPid != 0) {
        HANDLE h = OpenProcess(SYNCHRONIZE, FALSE, g_parentPid);
        if (h == NULL) return 0; /* the parent is already gone */
        HANDLE th = CreateThread(NULL, 0, parentWatcher, h, 0, NULL);
        if (th != NULL) CloseHandle(th);

        /* Match the Minecraft process' DPI awareness so GetClientRect and
         * the posted coordinates always live in the same pixel space. */
        HMODULE shcore = LoadLibraryA("shcore.dll");
        if (shcore != NULL) {
            typedef int (WINAPI *GetAwarenessFn)(HANDLE, int *);
            GetAwarenessFn getAwareness =
                    (GetAwarenessFn) (void *) GetProcAddress(shcore, "GetProcessDpiAwareness");
            if (getAwareness != NULL) {
                HANDLE ph = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, g_parentPid);
                if (ph != NULL) {
                    int awareness = 0; /* 0 = PROCESS_DPI_UNAWARE */
                    if (getAwareness(ph, &awareness) == 0 /* S_OK */ && awareness != 0) {
                        SetProcessDPIAware();
                        g_dpiMatched = TRUE;
                    }
                    CloseHandle(ph);
                }
            }
            FreeLibrary(shcore);
        }
    }
#endif
    char line[LINEBUF];

    while (fgets(line, sizeof(line), stdin) != NULL) {
        size_t n = strlen(line);
        while (n > 0 && (line[n - 1] == '\n' || line[n - 1] == '\r')) line[--n] = '\0';

        char cmd[32];
        if (sscanf(line, "%31s", cmd) != 1) continue; /* blank line */

        if (strcmp(cmd, "HELLO") == 0) {
#ifdef HELPER_MOCK
            outOk("OK %s", HELPER_VERSION_S);
#else
            if (g_parentPid == 0) {
                out("ERR NOPID");
            } else if (!findWindow(g_parentPid)) {
                out("ERR NOWINDOW");
            } else {
                outOk("OK %s%s", HELPER_VERSION_S, g_dpiMatched ? " dpi" : "");
            }
#endif
        } else if (strcmp(cmd, "PING") == 0) {
            out("PONG");
        } else if (strcmp(cmd, "QUIT") == 0) {
            out("OK");
            break;
        } else if (strcmp(cmd, "WINRECT") == 0) {
            int x, y, w, h, mini;
            if (winRect(&x, &y, &w, &h, &mini)) {
                outOk("OK %d %d %d %d %d", x, y, w, h, mini);
            } else {
                out("ERR NOWINDOW");
            }
        } else if (strcmp(cmd, "SLEEP") == 0) {
            char rest[64];
            int ms = 50;
            if (sscanf(line, "%*s %63s", rest) == 1) ms = atoi(rest);
            if (ms < 0) ms = 0;
            if (ms > 10000) ms = 10000;
            doSleep((DWORD) ms);
            out("OK");
        } else if (strcmp(cmd, "MHOVER") == 0) {
            long x, y;
            if (sscanf(line, "%*s %ld %ld", &x, &y) != 2) {
                out("ERR ARGS");
            } else if (postMsg(WM_MOUSEMOVE, 0, mouseLParam(x, y))) {
                out("OK");
            } else {
                out("ERR SEND");
            }
        } else if (strcmp(cmd, "MCLICK") == 0) {
            char which[8];
            long x = -1, y = -1;
            int nargs = sscanf(line, "%*s %7s %ld %ld", which, &x, &y);
            if (nargs < 1) {
                out("ERR ARGS");
            } else {
                UINT downMsg, upMsg;
                WPARAM downFlag;
                if (which[0] == 'R' || which[0] == 'r') {
                    downMsg = WM_RBUTTONDOWN; upMsg = WM_RBUTTONUP; downFlag = MK_RBUTTON;
                } else if (which[0] == 'M' || which[0] == 'm') {
                    downMsg = WM_MBUTTONDOWN; upMsg = WM_MBUTTONUP; downFlag = MK_MBUTTON;
                } else {
                    downMsg = WM_LBUTTONDOWN; upMsg = WM_LBUTTONUP; downFlag = MK_LBUTTON;
                }
                BOOL ok = TRUE;
                if (nargs == 3) {
                    ok = ok && postMsg(WM_MOUSEMOVE, 0, mouseLParam(x, y));
                } else if (!hwndValid() && !findWindow(g_parentPid)) {
                    ok = FALSE;
                }
                ok = ok && postMsg(downMsg, downFlag, mouseLParam(x, y));
                doSleep(15);
                ok = ok && postMsg(upMsg, 0, mouseLParam(x, y));
                if (ok) out("OK"); else out("ERR SEND");
            }
        } else if (strcmp(cmd, "MKEYDOWN") == 0 || strcmp(cmd, "MKEYUP") == 0
                || strcmp(cmd, "MKEY") == 0) {
            char vkStr[64];
            if (sscanf(line, "%*s %63s", vkStr) != 1) {
                out("ERR ARGS");
            } else {
                unsigned long vk = strtoul(vkStr, NULL, 0);
                int holdMs = 18;
                char holdStr[32];
                if (strcmp(cmd, "MKEY") == 0
                        && sscanf(line, "%*s %*s %31s", holdStr) == 1) {
                    holdMs = atoi(holdStr);
                    if (holdMs < 5) holdMs = 5;
                    if (holdMs > 1000) holdMs = 1000;
                }
                if (vk == 0 || vk > 0xFE) {
                    out("ERR VK");
                } else if (strcmp(cmd, "MKEYDOWN") == 0) {
                    if (postKey(vk, 0)) out("OK"); else out("ERR SEND");
                } else if (strcmp(cmd, "MKEYUP") == 0) {
                    if (postKey(vk, 1)) out("OK"); else out("ERR SEND");
                } else {
                    if (postKey(vk, 0)) {
                        doSleep((DWORD) holdMs);
                        if (postKey(vk, 1)) out("OK"); else out("ERR SEND");
                    } else {
                        out("ERR SEND");
                    }
                }
            }
        } else if (strcmp(cmd, "MCHAR") == 0) {
            const char *text = line + 5; /* skip "MCHAR" */
            while (*text == ' ' || *text == '\t') text++;
            BOOL ok = TRUE;
            /* minimal UTF-8 decode (command text is ASCII anyway) */
            const unsigned char *p = (const unsigned char *) text;
            while (*p != '\0' && ok) {
                unsigned long ch;
                unsigned char b0 = *p;
                if ((b0 & 0x80u) == 0) {
                    ch = b0;
                    p += 1;
                } else if ((b0 & 0xE0u) == 0xC0u && (p[1] & 0xC0u) == 0x80u) {
                    ch = ((unsigned long) (b0 & 0x1Fu) << 6) | (p[1] & 0x3Fu);
                    p += 2;
                } else if ((b0 & 0xF0u) == 0xE0u && (p[1] & 0xC0u) == 0x80u
                        && (p[2] & 0xC0u) == 0x80u) {
                    ch = ((unsigned long) (b0 & 0x0Fu) << 12)
                            | ((unsigned long) (p[1] & 0x3Fu) << 6) | (p[2] & 0x3Fu);
                    p += 3;
                } else {
                    ch = '?';
                    p += 1;
                }
                if (ch == 0) break;
                ok = postMsg(WM_CHAR, (WPARAM) ch, 1);
            }
            if (ok) out("OK"); else out("ERR SEND");
        } else {
            out("ERR UNKNOWN");
        }
    }
    return 0; /* stdin EOF: the JVM is gone - exit */
}
