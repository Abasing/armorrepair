/*
 * ArmorRepairHelper - native input bridge for the ArmorRepair Forge 1.8.9 mod.
 * Version 4.0.0 (protocol v4)
 *
 * ARCHITECTURE (modeled after the Abaser mod/exe split):
 *   The Minecraft mod does NOT inject packets or fake player input itself.
 *   It carries this helper inside its jar, unpacks it to a temp directory and
 *   runs it as an OWNED background process for the lifetime of the game.
 *   The helper performs every game-visible input at the OS/window level - the
 *   exact messages the vanilla client generates for physical input. The
 *   vanilla client code then builds and sends its own packets, transaction
 *   ids included.
 *
 * WHY THE MOUSE USES SendInput (protocol v4, the 3.0.0 postmortem):
 *   v3.0.0 posted WM_MOUSEMOVE with PostMessage. The live SkyPVP test proved
 *   that those posted moves NEVER moved the GUI cursor: the hovered-slot
 *   verification (GuiContainer.theSlot) kept reporting the slot under the
 *   player's REAL cursor while the posted target was somewhere else entirely,
 *   and the number-key swap then hit whatever the real cursor hovered - items
 *   from the main inventory landed in the hotbar. Posted WM_KEYDOWN/WM_CHAR
 *   messages DO work (LWJGL2's WndProc queues them), but mouse POSITION state
 *   did not follow posted moves. v4 therefore moves the cursor with
 *   SendInput(MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK) - a real input
 *   event through the Windows input stack, indistinguishable from hardware at
 *   window-message level. The mod saves the player's cursor first (MSAVE) and
 *   restores it when the flow ends (MREST). Because the target coordinates
 *   are computed from the Minecraft window rect, the move always lands inside
 *   the Minecraft window - the window under the cursor receives the message,
 *   so the input still goes ONLY to Minecraft even without focus.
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
 *   WINRECT                  -> OK <x> <y> <w> <h> <minimized>  (client rect,
 *                              x/y are its SCREEN position)
 *   MHOVER <x> <y>           -> OK   (SendInput absolute move; x,y are SCREEN
 *                              coordinates)
 *   MSAVE                    -> OK   (save the current cursor position)
 *   MREST                    -> OK   (restore the saved cursor position)
 *   MKEY <vk> [holdMs]       -> OK   (WM_KEYDOWN + WM_KEYUP, default 18 ms)
 *   MCHAR <text...>          -> OK   (WM_CHAR per character)
 *   SLEEP <ms>               -> OK   (debug convenience, 0..10000)
 *   QUIT                     -> OK, then exit 0
 *   Anything else            -> ERR UNKNOWN / ERR ARGS / ERR VK / ERR SEND
 *
 * SAFETY: keyboard input goes ONLY to the Minecraft window (found by parent
 * pid + window class "LWJGL"). The mouse is only ever moved to SCREEN
 * coordinates inside the Minecraft window (the mod computes them from the
 * window rect) and never outside the virtual desktop. The Minecraft window
 * is re-discovered automatically if it is recreated (fullscreen toggle) or if
 * a post fails.
 *
 * BUILD (real, Windows x64):
 *   x86_64-w64-mingw32-clang -O2 -Wall -Wextra -static \
 *       -o ArmorRepairHelper.exe ArmorRepairHelper.c -luser32
 * BUILD (mock, for protocol tests on Linux):
 *   cc -DHELPER_MOCK -O2 -Wall -Wextra -o helper_mock ArmorRepairHelper.c
 *   (every would-be Win32 call is logged to stderr by the mock layer)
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
typedef long LONG;
typedef void *HWND;
#define TRUE 1
#define FALSE 0

#define WM_KEYDOWN     256u
#define WM_KEYUP       257u
#define WM_CHAR        258u

/* the geometry types/constants the shared winRect layer needs (mirrors
 * winuser.h so the REAL readWindowRect/rectSane code compiles unchanged) */
typedef struct { long left, top, right, bottom; } RECT;
typedef struct { long x, y; } POINT;
#define SM_XVIRTUALSCREEN  76
#define SM_YVIRTUALSCREEN  77
#define SM_CXVIRTUALSCREEN 78
#define SM_CYVIRTUALSCREEN 79

static const char *HELPER_VERSION_S = "4.0.0-mock";
static HWND g_hwnd = (HWND) 0x1234;
static DWORD g_parentPid = 4242;
static long g_mockCursorX = 111, g_mockCursorY = 222;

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

/* Geometry mocks so the REAL winRect/readWindowRect/rectSane code (shared
 * section below) runs in the protocol tests: a 854x480 client rect whose
 * origin maps to screen (100,50) - the exact numbers the old hardcoded
 * winRect stub returned, now produced by the real conversion path.
 * ClientToScreen additionally trips the test when it is handed anything
 * but the freshly-read client origin: GetClientRect always reports
 * left/top (0,0), so any other pt content reaching a Win32 call is stack
 * garbage - exactly the uninitialized-POINT bug behind the live
 * "WINRECT: ERR RECT -1091305472 <y> 1920 1137" failures (4.2.0-13). */
static BOOL GetClientRect(HWND h, RECT *rc) {
    (void) h;
    rc->left = 0; rc->top = 0; rc->right = 854; rc->bottom = 480;
    return TRUE;
}
static BOOL ClientToScreen(HWND h, POINT *pt) {
    (void) h;
    if (pt->x != 0 || pt->y != 0) {
        fprintf(stderr, "CLIENTTOSCREEN uninitialized pt %ld %ld\n",
                pt->x, pt->y);
    }
    pt->x += 100;
    pt->y += 50;
    return TRUE;
}
static BOOL IsIconic(HWND h) { (void) h; return FALSE; }
static int GetSystemMetrics(int index) {
    switch (index) {
        case SM_XVIRTUALSCREEN:  return 0;
        case SM_YVIRTUALSCREEN:  return 0;
        case SM_CXVIRTUALSCREEN: return 1920;
        case SM_CYVIRTUALSCREEN: return 1080;
        default: return 0;
    }
}
static unsigned long vkToScan(unsigned long vk) {
    return vk >= 0x25u && vk <= 0x28u ? 0xE047u + (vk - 0x25u) : /* arrows "extended" */
           vk == 0x0Du ? 0x1Cu : vk; /* enter */
}
static BOOL isExtendedScan(unsigned long scan) { return (scan & 0xE000ul) != 0; }

/* v4 input layer: real SendInput/SetCursorPos become stderr logs */
static BOOL hoverScreenAbsolute(long sx, long sy) {
    if (sx < 0 || sy < 0 || sx >= 1920 || sy >= 1080) return FALSE;
    fprintf(stderr, "SENDINPUT move screen %ld %ld\n", sx, sy);
    return TRUE;
}
static BOOL saveCursor(long *x, long *y) { *x = g_mockCursorX; *y = g_mockCursorY; return TRUE; }
static BOOL restoreCursor(long x, long y) {
    fprintf(stderr, "SETCURSORPOS %ld %ld\n", x, y);
    g_mockCursorX = x; g_mockCursorY = y;
    return TRUE;
}

#else /* ======================= real Win32 build ======================= */
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdarg.h>

#define HELPER_VERSION_S "4.0.0"

static DWORD g_parentPid = 0;
static HWND  g_hwnd = NULL;      /* the Minecraft window */
static BOOL  g_dpiMatched = FALSE;
static POINT g_savedCursor;      /* MSAVE/MREST */
static BOOL  g_cursorSaved = FALSE;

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

/**
 * v4: move the cursor to SCREEN coordinates with a REAL input event
 * (SendInput, absolute, over the whole virtual desktop so multi-monitor
 * setups work). The OS then delivers a genuine WM_MOUSEMOVE to the window
 * under the cursor - which is the Minecraft window, because the mod computes
 * the target from the Minecraft window rect. Refuses anything outside the
 * virtual desktop: the helper never wanders the cursor off-screen.
 */
static BOOL hoverScreenAbsolute(long sx, long sy) {
    /* still gate on a live Minecraft window: never move the mouse when the
     * game is gone */
    if (!hwndValid() && !findWindow(g_parentPid)) return FALSE;

    int vx = GetSystemMetrics(SM_XVIRTUALSCREEN);
    int vy = GetSystemMetrics(SM_YVIRTUALSCREEN);
    int vw = GetSystemMetrics(SM_CXVIRTUALSCREEN);
    int vh = GetSystemMetrics(SM_CYVIRTUALSCREEN);
    if (vw <= 0 || vh <= 0) return FALSE;
    if (sx < (long) vx || sy < (long) vy
            || sx >= (long) vx + (long) vw || sy >= (long) vy + (long) vh) {
        return FALSE; /* off the virtual desktop - refused */
    }

    double nx = ((double) (sx - vx) * 65535.0) / (double) (vw - 1);
    double ny = ((double) (sy - vy) * 65535.0) / (double) (vh - 1);

    INPUT in;
    ZeroMemory(&in, sizeof(in));
    in.type = INPUT_MOUSE;
    in.mi.dwFlags = MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK;
    in.mi.dx = (LONG) (nx >= 0 ? nx + 0.5 : nx - 0.5);
    in.mi.dy = (LONG) (ny >= 0 ? ny + 0.5 : ny - 0.5);
    return SendInput(1, &in, sizeof(INPUT)) == 1;
}

/** Save the player's cursor position (called once per repair flow). */
static BOOL saveCursor(long *x, long *y) {
    POINT pt;
    if (!GetCursorPos(&pt)) return FALSE;
    g_savedCursor = pt;
    g_cursorSaved = TRUE;
    *x = pt.x;
    *y = pt.y;
    return TRUE;
}

/** Restore the cursor position saved by MSAVE (SetCursorPos is enough - this
 *  is a courtesy restore, not a game-visible input). */
static BOOL restoreCursor(long x, long y) {
    return SetCursorPos((int) x, (int) y);
}

#endif /* HELPER_MOCK */

/* ------------------------------------------------------------ shared layer */

#define LINEBUF 8192

/**
 * A client rect a real window can produce: the client origin sits on (or a
 * little around) the virtual desktop and the size fits inside it. The live
 * 4.1.0 and 4.2.0-13 runs showed client origins like -1141505040 /
 * -1091305472 that drifted per query while the same HWND still delivered
 * keys - the root cause was readWindowRect handing an uninitialized POINT
 * to ClientToScreen (fixed below), and this check stays as the last line
 * of defense: a stale/recycled HWND or a DPI-desynced read must never
 * drive a cursor move.
 */
static BOOL rectSane(long x, long y, long w, long h) {
    long vx = GetSystemMetrics(SM_XVIRTUALSCREEN);
    long vy = GetSystemMetrics(SM_YVIRTUALSCREEN);
    long vw = GetSystemMetrics(SM_CXVIRTUALSCREEN);
    long vh = GetSystemMetrics(SM_CYVIRTUALSCREEN);
    if (vw <= 0 || vh <= 0) return FALSE;
    if (w <= 0 || h <= 0 || w > vw || h > vh) return FALSE;
    return x >= vx - 128 && y >= vy - 128
            && x <= vx + vw && y <= vy + vh;
}

/** One GetClientRect + ClientToScreen read of the cached window. */
static BOOL readWindowRect(int *x, int *y, int *w, int *h, int *mini) {
    POINT pt;
    RECT rc;
    if (!GetClientRect(g_hwnd, &rc)) return FALSE;
    /* ClientToScreen transforms the point SUPPLIED in pt - it does not
     * write the client origin into it. pt is therefore initialized with
     * the client rect's top-left (GetClientRect always reports (0,0)
     * there) so the call converts the client origin. Feeding it
     * uninitialized turned stack garbage into client origins like
     * -1091305472 next to a perfectly valid 1920x1137 client size - the
     * live 4.2.0-13 "WINRECT: ERR RECT" failures. */
    pt.x = rc.left;
    pt.y = rc.top;
    if (!ClientToScreen(g_hwnd, &pt)) return FALSE;
    *x = pt.x;
    *y = pt.y;
    *w = rc.right - rc.left;
    *h = rc.bottom - rc.top;
    if (*w <= 0 || *h <= 0) return FALSE;
    *mini = IsIconic(g_hwnd) ? 1 : 0;
    return TRUE;
}

static BOOL winRect(int *x, int *y, int *w, int *h, int *mini) {
    /* the cached window is tried first; an implausible rect (stale/recycled
     * HWND or a DPI-desynced read) re-discovers the window once and retries,
     * mirroring how postMsg retries its PostMessage */
    if (hwndValid() && readWindowRect(x, y, w, h, mini)
            && rectSane(*x, *y, *w, *h)) return TRUE;
    if (!findWindow(g_parentPid)) return FALSE;
    if (!readWindowRect(x, y, w, h, mini)) return FALSE;
    return rectSane(*x, *y, *w, *h);
}

/**
 * lParam for a key message with a proper scancode. LWJGL2 maps the posted
 * VIRTUAL KEY (wParam) to the LWJGL keycode through
 * WindowsKeycodes.mapVirtualKeyToLWJGLCode - the scancode itself is only
 * used to disambiguate L/R shift and the extended flag (WindowsKeyboard.
 * translateExtended). A correct scancode still matters so the posted key
 * is indistinguishable from physical input at every level, and for the
 * down/up dedup filter the lParam state bits (30/31) are what count.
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

#ifdef HELPER_MOCK
int main(void) {
    /* the mock never parses argv / discovers a window; keep the symbols so
     * the shared layer compiles identically in both builds */
    (void) g_parentPid;
    (void) findWindow;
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

        /* Match the Minecraft process' DPI awareness so GetClientRect,
         * GetSystemMetrics and the SendInput coordinates all live in the
         * same pixel space. */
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
            int x = 0, y = 0, w = 0, h = 0, mini = 0;
            if (winRect(&x, &y, &w, &h, &mini)) {
                outOk("OK %d %d %d %d %d", x, y, w, h, mini);
            } else {
                /* the refused read goes back to the mod so a corrupted
                 * window rect shows up in the mod's log verbatim */
                outOk("ERR RECT %d %d %d %d", x, y, w, h);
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
            } else if (hoverScreenAbsolute(x, y)) {
                out("OK");
            } else {
                out("ERR SEND");
            }
        } else if (strcmp(cmd, "MSAVE") == 0) {
            long x, y;
            if (saveCursor(&x, &y)) out("OK");
            else out("ERR CURSOR");
        } else if (strcmp(cmd, "MREST") == 0) {
#ifndef HELPER_MOCK
            if (!g_cursorSaved) {
                out("ERR NOSAVE");
            } else if (restoreCursor(g_savedCursor.x, g_savedCursor.y)) {
                out("OK");
            } else {
                out("ERR CURSOR");
            }
#else
            if (restoreCursor(g_mockCursorX, g_mockCursorY)) out("OK");
            else out("ERR CURSOR");
#endif
        } else if (strcmp(cmd, "MKEY") == 0) {
            char vkStr[64];
            if (sscanf(line, "%*s %63s", vkStr) != 1) {
                out("ERR ARGS");
            } else {
                unsigned long vk = strtoul(vkStr, NULL, 0);
                int holdMs = 18;
                char holdStr[32];
                if (sscanf(line, "%*s %*s %31s", holdStr) == 1) {
                    holdMs = atoi(holdStr);
                    if (holdMs < 5) holdMs = 5;
                    if (holdMs > 1000) holdMs = 1000;
                }
                if (vk == 0 || vk > 0xFE) {
                    out("ERR VK");
                } else if (postKey(vk, 0)) {
                    doSleep((DWORD) holdMs);
                    if (postKey(vk, 1)) out("OK"); else out("ERR SEND");
                } else {
                    out("ERR SEND");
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
