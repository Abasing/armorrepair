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
 *   HELLO                    -> OK <version> pA=<parentAwareness> hA=<helperAwareness>
 *                               wA=<windowAwareness> matched=<0|1>
 *                               (caches the MC window + DPI; the awareness
 *                               values are read back, not assumed; -1 =
 *                               query unsupported on this Windows build;
 *                               matched is only 1 when the READBACK equals
 *                               the target awareness)
 *   PING                     -> PONG
 *   WINRECT                  -> OK <x> <y> <w> <h> <minimized> <vx> <vy> <vw> <vh>
 *                               (client rect; x/y are its SCREEN position;
 *                               vx/vy/vw/vh = the virtual desktop metrics
 *                               in the same awareness space)
 *   MHOVER <x> <y>           -> OK <ax> <ay> <px> <py>  (SendInput absolute
 *                               move to SCREEN x,y, then a REAL readback:
 *                               ax/ay = GetCursorPos, px/py =
 *                               GetPhysicalCursorPos; 1 px slack covers
 *                               normalization rounding, anything beyond it
 *                               is refused)
 *                               ERR MOVE <x> <y> <ax> <ay> - submission
 *                               succeeded but the cursor did not reach the
 *                               requested point; ERR SEND - refused/off-desktop
 *   MSAVE                    -> OK   (save the current cursor position)
 *   MREST                    -> OK   (restore the saved cursor position)
 *   MKEY <vk> [holdMs]       -> OK   (WM_KEYDOWN + WM_KEYUP, default 18 ms)
 *   MCHORD <modVk> <keyVk>   -> OK   (v4.2.0: hold mod, tap key, release mod -
 *                                     the vanilla Ctrl+Q whole-stack drop as
 *                                     one chord; the mod is NEVER left down
 *                                     on a failed key post)
 *   MBTN <L|R|M> <1|0>       -> OK   (v4.3.0: press/release a mouse button
 *                                     with SendInput - the bow helper's
 *                                     draw/release and the repair flow's
 *                                     right-click wear-back. A DOWN event
 *                                     requires the Minecraft window to BE
 *                                     the foreground window (ERR FOCUS:
 *                                     a click must never land in another
 *                                     app the user alt-tabbed into); the
 *                                     UP event skips that check so a held
 *                                     button can never stay stuck)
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

/* mouse button injection flags (winuser.h values; the mock has no windows.h) */
#define MOUSEEVENTF_LEFTDOWN    0x0002u
#define MOUSEEVENTF_LEFTUP      0x0004u
#define MOUSEEVENTF_RIGHTDOWN   0x0008u
#define MOUSEEVENTF_RIGHTUP     0x0010u
#define MOUSEEVENTF_MIDDLEDOWN  0x0020u
#define MOUSEEVENTF_MIDDLEUP    0x0040u

/* the geometry types/constants the shared winRect layer needs (mirrors
 * winuser.h so the REAL readWindowRect/rectSane code compiles unchanged) */
typedef struct { long left, top, right, bottom; } RECT;
typedef struct { long x, y; } POINT;
#define SM_XVIRTUALSCREEN  76
#define SM_YVIRTUALSCREEN  77
#define SM_CXVIRTUALSCREEN 78
#define SM_CYVIRTUALSCREEN 79

static const char *HELPER_VERSION_S = "4.3.0-mock";
static HWND g_hwnd = (HWND) 0x1234;
static DWORD g_parentPid = 4242;
static long g_mockCursorX = 111, g_mockCursorY = 222;
static POINT g_savedCursor;      /* MSAVE/MREST */
static BOOL  g_cursorSaved = FALSE;

/* shared-layer prototypes (defined below, shared by both builds) */
static BOOL normalizeAbsolute(long sx, long sy, long *nx, long *ny);
static void dpiPlan(int parent, int window, int *target, BOOL *verifiable);

/* mock fault knobs (protocol_test.sh sets them per run):
 *   AR_MOCK_MISS="dx dy"      the cursor lands offset by (dx,dy) - the
 *                             post-move readback must report ERR MOVE
 *   AR_MOCK_RECT="x y w h"    GetClientRect reports this (invalid-geometry
 *                             tests: w/h 0 or absurd)
 *   AR_MOCK_ORIGIN="x y"      the client origin on screen (negative-
 *                             origin / multi-monitor tests)
 *   AR_MOCK_DESK="vx vy vw vh" the virtual desktop GetSystemMetrics returns
 */
static long g_mockMissX = 0, g_mockMissY = 0;
static RECT g_mockRect = {0, 0, 854, 480};
static long g_mockOriginX = 100, g_mockOriginY = 50;
static int g_mockDeskX = 0, g_mockDeskY = 0, g_mockDeskW = 1920, g_mockDeskH = 1080;
/* v4.3.0 mouse-button injection knobs (see sendMouseButton below):
 * AR_MOCK_FOCUS=0 -> the MC window is NOT foreground (DOWN answers ERR
 * FOCUS, UP still OK); AR_MOCK_SENDFAIL=1 -> SendInput fails (ERR SEND). */
static int g_mockForeground = 1;
static int g_mockSendFail = 0;

static void mockEnvPoint(const char *name, long *x, long *y) {
    const char *v = getenv(name);
    if (v != NULL && sscanf(v, "%ld %ld", x, y) == 2) return;
}
static void mockInitKnobs(void) {
    const char *v = getenv("AR_MOCK_MISS");
    if (v != NULL) mockEnvPoint("AR_MOCK_MISS", &g_mockMissX, &g_mockMissY);
    v = getenv("AR_MOCK_RECT");
    if (v != NULL
            && sscanf(v, "%ld %ld %ld %ld", &g_mockRect.left, &g_mockRect.top,
                      &g_mockRect.right, &g_mockRect.bottom) != 4) {
        g_mockRect.left = 0; g_mockRect.top = 0; g_mockRect.right = 854; g_mockRect.bottom = 480;
    }
    v = getenv("AR_MOCK_ORIGIN");
    if (v != NULL) mockEnvPoint("AR_MOCK_ORIGIN", &g_mockOriginX, &g_mockOriginY);
    v = getenv("AR_MOCK_DESK");
    if (v != NULL
            && sscanf(v, "%d %d %d %d", &g_mockDeskX, &g_mockDeskY,
                      &g_mockDeskW, &g_mockDeskH) != 4) {
        g_mockDeskX = 0; g_mockDeskY = 0; g_mockDeskW = 1920; g_mockDeskH = 1080;
    }
    v = getenv("AR_MOCK_FOCUS");
    if (v != NULL) g_mockForeground = atoi(v);
    v = getenv("AR_MOCK_SENDFAIL");
    if (v != NULL) g_mockSendFail = atoi(v);
}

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
    *rc = g_mockRect;
    return TRUE;
}
static BOOL ClientToScreen(HWND h, POINT *pt) {
    (void) h;
    if (pt->x != 0 || pt->y != 0) {
        fprintf(stderr, "CLIENTTOSCREEN uninitialized pt %ld %ld\n",
                pt->x, pt->y);
    }
    pt->x += g_mockOriginX;
    pt->y += g_mockOriginY;
    return TRUE;
}
static BOOL IsIconic(HWND h) { (void) h; return FALSE; }
static int GetSystemMetrics(int index) {
    switch (index) {
        case SM_XVIRTUALSCREEN:  return g_mockDeskX;
        case SM_YVIRTUALSCREEN:  return g_mockDeskY;
        case SM_CXVIRTUALSCREEN: return g_mockDeskW;
        case SM_CYVIRTUALSCREEN: return g_mockDeskH;
        default: return 0;
    }
}
static unsigned long vkToScan(unsigned long vk) {
    return vk >= 0x25u && vk <= 0x28u ? 0xE047u + (vk - 0x25u) : /* arrows "extended" */
           vk == 0x0Du ? 0x1Cu : vk; /* enter */
}
static BOOL isExtendedScan(unsigned long scan) { return (scan & 0xE000ul) != 0; }

/* v4 input layer: SendInput + cursor readback, modeled with the fault
 * knobs. The requested point is normalized through the SHARED
 * normalizeAbsolute() (the real math, compiled into this build too) and
 * the modeled cursor lands exactly on it - unless AR_MOCK_MISS offsets
 * the arrival, which must surface as ERR MOVE. */
static BOOL hoverScreenAbsolute(long sx, long sy, long *ax, long *ay,
                                long *px, long *py) {
    *ax = *ay = *px = *py = -1;
    long nx, ny;
    if (!normalizeAbsolute(sx, sy, &nx, &ny)) return FALSE;
    fprintf(stderr, "SENDINPUT move screen %ld %ld\n", sx, sy);
    long mx = sx + g_mockMissX, my = sy + g_mockMissY;
    g_mockCursorX = mx; g_mockCursorY = my;
    *ax = mx; *ay = my; *px = mx; *py = my;
    return TRUE;
}
static BOOL GetCursorPos(POINT *pt) {
    pt->x = g_mockCursorX; pt->y = g_mockCursorY;
    return TRUE;
}

/* v4.3.0 mouse-button injection mocks. AR_MOCK_FOCUS=0 models the user
 * alt-tabbing away (the Minecraft window is NOT foreground - every DOWN
 * must answer ERR FOCUS, while the UP must still succeed so a held button
 * can never stay stuck); AR_MOCK_SENDFAIL=1 models a failed SendInput. */

static HWND GetForegroundWindow(void) {
    return g_mockForeground ? g_hwnd : (HWND) 0x9999;
}

static BOOL sendMouseButton(DWORD flags, int isDown, BOOL *focusRefused) {
    *focusRefused = FALSE;
    const char *name = flags == MOUSEEVENTF_RIGHTDOWN || flags == MOUSEEVENTF_RIGHTUP ? "R"
                     : flags == MOUSEEVENTF_MIDDLEDOWN || flags == MOUSEEVENTF_MIDDLEUP ? "M"
                     : "L";
    if (g_mockSendFail) return FALSE;
    if (isDown && GetForegroundWindow() != g_hwnd) {
        *focusRefused = TRUE;
        return FALSE;
    }
    fprintf(stderr, "SENDINPUT btn=%s %s\n", name, isDown ? "down" : "up");
    return TRUE;
}
static BOOL SetCursorPos(long x, long y) {
    fprintf(stderr, "SETCURSORPOS %ld %ld\n", x, y);
    g_mockCursorX = x; g_mockCursorY = y;
    return TRUE;
}
static BOOL saveCursor(long *x, long *y) {
    POINT pt;
    if (!GetCursorPos(&pt)) return FALSE;
    g_savedCursor = pt;
    g_cursorSaved = TRUE;
    *x = pt.x;
    *y = pt.y;
    return TRUE;
}
static BOOL restoreCursor(long x, long y) { return SetCursorPos(x, y); }

/* DPI-selection stubs: the shared WINRECT/MHOVER handlers bracket every
 * coordinate operation with enterWindowContext/leaveWindowContext - in the
 * mock build there is no awareness to switch, so both are no-ops. */
static void enterWindowContext(void) {}
static void leaveWindowContext(void) {}

#else /* ======================= real Win32 build ======================= */
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdarg.h>

#define HELPER_VERSION_S "4.3.0"

static DWORD g_parentPid = 0;
static HWND  g_hwnd = NULL;      /* the Minecraft window */
static POINT g_savedCursor;      /* MSAVE/MREST */
static BOOL  g_cursorSaved = FALSE;

/* shared-layer prototypes (defined below, shared by both builds) */
static BOOL normalizeAbsolute(long sx, long sy, long *nx, long *ny);
static void dpiPlan(int parent, int window, int *target, BOOL *verifiable);
static BOOL hwndValid(void);

/* ---------------- v4.1.0 DPI-awareness module ----------------
 *
 * WHY THIS EXISTS: 1.8.9 + LWJGL2 never sets a DPI awareness itself, but
 * launchers / mods / manifests can, and Windows then lies DIFFERENTLY to
 * each awareness level: an unaware process sees virtualized coordinates,
 * a system-aware process sees physical primary-monitor coordinates, and
 * a per-monitor-aware process sees physical coordinates everywhere. The
 * helper must live in EXACTLY the same pixel space the Minecraft window
 * does, or every coordinate it reads and every cursor move it makes is
 * scaled by the wrong factor.
 *
 * THE BUG THIS REPLACES: the 4.0.0 helper treated awareness 1 and 2
 * identically - it called SetProcessDPIAware() for any non-zero parent
 * value and set g_dpiMatched just because a setter was called. But
 * SetProcessDPIAware() only ever sets SYSTEM awareness (MSDN "SetProcess
 * DPIAware function: sets the current process to system-DPI-aware"), so
 * a per-monitor parent silently degraded to system awareness while the
 * helper reported a match.
 *
 * WHAT THIS MODULE DOES INSTEAD (MSDN "High DPI Desktop Application
 * Development on Windows"):
 *   1. query the parent JVM's PROCESS_DPI_AWARENESS (shcore,
 *      Win8.1+; GetProcessDPIAware fallback, Vista+, system only);
 *   2. pick the awareness to request: the MC window's EFFECTIVE
 *      awareness when the Win10 window query exists, else the parent
 *      process value - the window can legally differ from its process
 *      default (thread/window contexts), and the window is where the
 *      coordinates must line up;
 *   3. request it with the API that can actually express it:
 *      SetProcessDpiAwareness(PER_MONITOR) for 2 (shcore, Win8.1+),
 *      SetProcessDPIAware() for 1, nothing for 0;
 *   4. READ THE AWARENESS BACK and only report a match when the value
 *      actually equals the target - a called-but-ignored setter is the
 *      documented failure mode, never a match;
 *   5. when the MC window's effective awareness differs from the
 *      helper's process awareness, run every coordinate operation
 *      (WINRECT reads, MHOVER move + readback, MSAVE/MREST) under
 *      SetThreadDpiAwarenessContext(window context), restored right
 *      after - the documented way to interact with a window whose
 *      awareness differs from the calling thread (Win10 1607+). The
 *      scope is explicit: enter before the reads, leave after the
 *      readback, no awareness-dependent call in between or after.
 *
 * Everything is resolved dynamically so the helper still runs on Win7
 * (no shcore, no window contexts): unsupported paths degrade to the
 * documented fallback and the HELLO diagnostic reports the truth
 * (pA/hA/wA/matched) instead of claiming success. */
typedef int AR_AWARENESS;                    /* 0 unaware / 1 system / 2 per-monitor */
typedef HANDLE AR_DPI_CTX;                   /* DPI_AWARENESS_CONTEXT */
typedef long HRESULT_AR;
typedef HRESULT_AR (WINAPI *GetProcessDpiAwareness_t)(HANDLE, AR_AWARENESS *);
typedef HRESULT_AR (WINAPI *SetProcessDpiAwareness_t)(AR_AWARENESS);
typedef AR_DPI_CTX (WINAPI *GetWindowDpiAwarenessContext_t)(HWND);
typedef int (WINAPI *GetAwarenessFromDpiAwarenessContext_t)(AR_DPI_CTX);
typedef AR_DPI_CTX (WINAPI *SetThreadDpiAwarenessContext_t)(AR_DPI_CTX);
typedef BOOL (WINAPI *GetProcessDPIAware_t)(void);

static GetProcessDpiAwareness_t pGetProcessDpiAwareness;
static SetProcessDpiAwareness_t pSetProcessDpiAwareness;
static GetWindowDpiAwarenessContext_t pGetWindowDpiAwarenessContext;
static GetAwarenessFromDpiAwarenessContext_t pGetAwarenessFromDpiAwarenessContext;
static SetThreadDpiAwarenessContext_t pSetThreadDpiAwarenessContext;
static GetProcessDPIAware_t pGetProcessDPIAware;

static int g_parentAwareness = -1;   /* the JVM's value, -1 unknown */
static int g_helperAwareness = -1;   /* readback after the init attempt */
static int g_windowAwareness = -1;   /* the MC window's effective value */
static BOOL g_dpiMatched = FALSE;    /* verified by READBACK, not a setter */
static AR_DPI_CTX g_windowCtx;       /* captured when the window query exists */
static AR_DPI_CTX g_prevThreadCtx;
static BOOL g_inWindowCtx = FALSE;

static void dpiResolveApis(void) {
    HMODULE sh = GetModuleHandleA("shcore.dll");
    if (sh == NULL) sh = LoadLibraryA("shcore.dll"); /* stays loaded: the pointers must remain valid */
    if (sh != NULL) {
        pGetProcessDpiAwareness = (GetProcessDpiAwareness_t) (void *)
                GetProcAddress(sh, "GetProcessDpiAwareness");
        pSetProcessDpiAwareness = (SetProcessDpiAwareness_t) (void *)
                GetProcAddress(sh, "SetProcessDpiAwareness");
    }
    HMODULE u32 = GetModuleHandleA("user32.dll");
    if (u32 != NULL) {
        pGetWindowDpiAwarenessContext = (GetWindowDpiAwarenessContext_t) (void *)
                GetProcAddress(u32, "GetWindowDpiAwarenessContext");       /* Win10 1607+ */
        pGetAwarenessFromDpiAwarenessContext = (GetAwarenessFromDpiAwarenessContext_t) (void *)
                GetProcAddress(u32, "GetAwarenessFromDpiAwarenessContext"); /* Win10 1607+ */
        pSetThreadDpiAwarenessContext = (SetThreadDpiAwarenessContext_t) (void *)
                GetProcAddress(u32, "SetThreadDpiAwarenessContext");        /* Win10 1607+ */
        pGetProcessDPIAware = (GetProcessDPIAware_t) (void *)
                GetProcAddress(u32, "GetProcessDPIAware");                  /* Vista+ */
    }
}

/** Read a process' awareness: 0/1/2, or -1 when it cannot be determined. */
static int queryProcessAwareness(HANDLE process) {
    if (pGetProcessDpiAwareness != NULL) {
        AR_AWARENESS value = -1;
        if (pGetProcessDpiAwareness(process, &value) == 0 /* S_OK */
                && value >= 0 && value <= 2) {
            return (int) value;
        }
        return -1;
    }
    /* pre-Win8.1: GetProcessDPIAware (Vista+) sees only the CALLING
     * process and only 0/1 exist there */
    if (process == NULL || process == GetCurrentProcess()) {
        if (pGetProcessDPIAware != NULL) return pGetProcessDPIAware() ? 1 : 0;
        return -1;
    }
    return -1;
}

/**
 * Request an awareness with the API that can actually express it.
 * target 2 without shcore (pre-Win8.1) falls back to SetProcessDPIAware()
 * - a DOCUMENTED downgrade to system awareness, and the readback below
 * will report the truth instead of pretending the per-monitor request
 * worked. target 0 cannot be set (awareness cannot be un-set): a fresh
 * helper process is unaware by default, which readback confirms.
 */
static void applyAwareness(int target) {
    if (target == 1) {
        SetProcessDPIAware();
    } else if (target == 2) {
        if (pSetProcessDpiAwareness != NULL) {
            pSetProcessDpiAwareness(2 /* PROCESS_PER_MONITOR_DPI_AWARE */);
        } else {
            SetProcessDPIAware(); /* downgrade - readback decides the verdict */
        }
    }
    /* target 0: nothing to do (see above) */
}

/** The window's effective awareness: 0/1/2, or -1 unsupported/unknown. */
static int queryWindowAwareness(HWND hwnd) {
    if (pGetWindowDpiAwarenessContext == NULL
            || pGetAwarenessFromDpiAwarenessContext == NULL) {
        return -1;
    }
    AR_DPI_CTX ctx = pGetWindowDpiAwarenessContext(hwnd);
    if (ctx == NULL) return -1;
    int value = pGetAwarenessFromDpiAwarenessContext(ctx);
    return (value >= 0 && value <= 2) ? value : -1;
}

/** Capture the window context + effective awareness ( HELLO / rediscovery). */
static void updateWindowAwareness(void) {
    if (!hwndValid()
            || pGetWindowDpiAwarenessContext == NULL
            || pGetAwarenessFromDpiAwarenessContext == NULL) {
        g_windowAwareness = -1;
        g_windowCtx = NULL;
        return;
    }
    g_windowCtx = pGetWindowDpiAwarenessContext(g_hwnd);
    g_windowAwareness = queryWindowAwareness(g_hwnd);
}

/**
 * Scope EVERY coordinate operation to the Minecraft window's own
 * awareness context when it differs from the helper's process default.
 * When the queries are unsupported (pre-1607) or the contexts agree this
 * is a no-op - the operations then run in the process context, which the
 * init step aligned with the window anyway.
 */
static void enterWindowContext(void) {
    g_inWindowCtx = FALSE;
    if (g_windowCtx == NULL || pSetThreadDpiAwarenessContext == NULL) return;
    g_prevThreadCtx = pSetThreadDpiAwarenessContext(g_windowCtx);
    if (g_prevThreadCtx != NULL) g_inWindowCtx = TRUE;
}

static void leaveWindowContext(void) {
    if (g_inWindowCtx && pSetThreadDpiAwarenessContext != NULL
            && g_prevThreadCtx != NULL) {
        pSetThreadDpiAwarenessContext(g_prevThreadCtx);
    }
    g_inWindowCtx = FALSE;
}

/** The whole init: resolve, query parent, request, VERIFY by readback. */
static void dpiInit(void) {
    dpiResolveApis();
    int parent = -1;
    if (g_parentPid != 0) {
        HANDLE ph = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, g_parentPid);
        if (ph != NULL) {
            parent = queryProcessAwareness(ph);
            CloseHandle(ph);
        }
    }
    /* the window does not reliably exist yet at startup; the window
     * context is captured at HELLO and re-captured on every rediscovery */
    int target;
    BOOL verifiable;
    dpiPlan(parent, -1, &target, &verifiable);
    applyAwareness(target);
    g_helperAwareness = queryProcessAwareness(GetCurrentProcess());
    g_parentAwareness = parent;
    g_dpiMatched = verifiable && target >= 0 && g_helperAwareness == target;
}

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
    if (found != NULL) updateWindowAwareness(); /* the context travels with the window */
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
 *
 * v4.1.0: a successful SendInput() SUBMISSION is not proof the cursor
 * arrived. The move is verified by reading the cursor back - GetCursorPos
 * (the caller's awareness space, comparable with the requested point) and
 * GetPhysicalCursorPos (never virtualized, the physical truth) - and the
 * actual positions are handed back to the protocol layer, which refuses
 * the move when the cursor did not reach the requested point.
 *
 * v4.1.1: SendInput only QUEUES the injected event - the system input
 * processing applies the absolute move a moment later, and a readback
 * taken on the very next instruction can still see the pre-move position.
 * The live 4.2.0-17 run hit exactly that ~5% of the time ("ERR MOVE
 * 936 457 960 591" with 960,591 = the cursor's parked pre-move position,
 * sometimes twice in a row through the rollback) - a false refusal that
 * read a real queue, not a real miss. The verification itself stays
 * strict - the cursor MUST arrive - but the readback now polls a bounded
 * settle window instead of sampling exactly once; a genuinely stuck
 * cursor still answers ERR MOVE after the window.
 */
static BOOL hoverScreenAbsolute(long sx, long sy, long *ax, long *ay,
                                long *px, long *py) {
    *ax = *ay = *px = *py = -1;
    /* still gate on a live Minecraft window: never move the mouse when the
     * game is gone */
    if (!hwndValid() && !findWindow(g_parentPid)) return FALSE;

    long nx, ny;
    if (!normalizeAbsolute(sx, sy, &nx, &ny)) return FALSE; /* off-desktop refused */

    INPUT in;
    ZeroMemory(&in, sizeof(in));
    in.type = INPUT_MOUSE;
    in.mi.dwFlags = MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK;
    in.mi.dx = (LONG) nx;
    in.mi.dy = (LONG) ny;
    if (SendInput(1, &in, sizeof(INPUT)) != 1) return FALSE; /* exactly one event */

    /* bounded settle window: first read immediately (the fast path adds
     * no delay at all), then re-read until the arrival is visible or the
     * window closes. Sleep granularity is ~10-15 ms on Windows, so this
     * caps at a handful of retries; only a genuinely non-arriving move
     * pays the window. */
    POINT actual, physical;
    actual.x = actual.y = -1;
    physical.x = physical.y = -1;
    DWORD settleDeadline = GetTickCount() + 60;
    for (;;) {
        if (GetCursorPos(&actual)) {
            *ax = actual.x;
            *ay = actual.y;
        }
        if (GetPhysicalCursorPos(&physical)) {
            *px = physical.x;
            *py = physical.y;
        }
        if (labs(*ax - sx) <= 1 && labs(*ay - sy) <= 1) break; /* arrived */
        if (GetTickCount() >= settleDeadline) break;            /* genuinely stuck */
        Sleep(2);
    }
    return TRUE;
}

/** Save the player's cursor position (called once per repair flow). */
static BOOL saveCursor(long *x, long *y) {
    POINT pt;
    enterWindowContext();
    BOOL ok = GetCursorPos(&pt);
    leaveWindowContext();
    if (!ok) return FALSE;
    g_savedCursor = pt;
    g_cursorSaved = TRUE;
    *x = pt.x;
    *y = pt.y;
    return TRUE;
}

/** Restore the cursor position saved by MSAVE (SetCursorPos is enough - this
 *  is a courtesy restore, not a game-visible input). Same awareness scope
 *  as the save so the coordinates round-trip in one space. */
static BOOL restoreCursor(long x, long y) {
    enterWindowContext();
    BOOL ok = SetCursorPos((int) x, (int) y);
    leaveWindowContext();
    return ok;
}

/**
 * v4.3.0: press or release a mouse button with SendInput - the same REAL
 * input channel the cursor move uses (MOUSEEVENTF_xDOWN / xUP). This is
 * the bow helper's draw/release and the repair flow's right-click
 * wear-back.
 *
 * The injected BUTTON event is delivered to the window UNDER THE CURSOR
 * (it is not a posted message targeted at a hwnd), so a DOWN requires the
 * Minecraft window to BE the foreground window - a right click must never
 * land in another application the user alt-tabbed into, and a stuck
 * down-state in a foreign app is far worse than a refused click (the
 * caller answers ERR FOCUS). The UP event skips the foreground check ON
 * PURPOSE: releasing a held button must always succeed, because a button
 * left down corrupts every later click of the session (the Java cleanup
 * paths rely on this).
 */
static BOOL sendMouseButton(DWORD flags, int isDown, BOOL *focusRefused) {
    *focusRefused = FALSE;
    if (!hwndValid() && !findWindow(g_parentPid)) return FALSE;
    if (isDown && GetForegroundWindow() != g_hwnd) {
        *focusRefused = TRUE;
        return FALSE;
    }
    INPUT in;
    ZeroMemory(&in, sizeof(in));
    in.type = INPUT_MOUSE;
    in.mi.dwFlags = flags;
    return SendInput(1, &in, sizeof(INPUT)) == 1; /* exactly one event */
}

#endif /* HELPER_MOCK */

/* ------------------------------------------------------------ shared layer */

#define LINEBUF 8192

/**
 * THE DPI DECISION - pure and unit-tested through DIAGDPI in the mock
 * build. Given the parent JVM's awareness and (when the Win10 query
 * exists) the Minecraft window's EFFECTIVE awareness, decide:
 *   - target: what awareness the helper must live in. The window wins
 *     when its query is supported - the window can legally carry its own
 *     context (thread/window-level awareness, Win10 1607+) and the
 *     coordinates must line up with the WINDOW, not the process default.
 *     Otherwise the parent process value is the best available proxy.
 *     -1 everywhere (query impossible, Win7 without shcore): assume
 *     unaware - the 1.8.9 JVM default - and stay unaware too, which
 *     keeps both sides in the same (virtualized) space.
 *   - verifiable: whether a readback can actually verify the target
 *     (0/1/2 can; -1 cannot). matched = verifiable && readback == target
 *     is computed by the caller - a called-but-ignored setter is NEVER a
 *     match.
 */
static void dpiPlan(int parent, int window, int *target, BOOL *verifiable) {
    int t = window >= 0 ? window : parent;
    if (t < 0) t = 0; /* nothing queryable: match the unaware default */
    *target = t;
    *verifiable = (t == 0 || t == 1 || t == 2) ? TRUE : FALSE;
}

/**
 * Screen point -> SendInput MOUSEEVENTF_ABSOLUTE|MOUSEEVENTF_VIRTUALDESK
 * 0..65535 normalization over the virtual desktop (shared by both builds
 * so the protocol test exercises the REAL math). Negative virtual-desktop
 * origins (left/above the primary monitor) and multi-monitor layouts are
 * handled by anchoring on the origin, not by clamping. Returns FALSE for
 * points off the virtual desktop - the helper never wanders the cursor
 * off-screen.
 */
static BOOL normalizeAbsolute(long sx, long sy, long *nx, long *ny) {
    int vx = GetSystemMetrics(SM_XVIRTUALSCREEN);
    int vy = GetSystemMetrics(SM_YVIRTUALSCREEN);
    int vw = GetSystemMetrics(SM_CXVIRTUALSCREEN);
    int vh = GetSystemMetrics(SM_CYVIRTUALSCREEN);
    if (vw <= 0 || vh <= 0) return FALSE;
    if (sx < (long) vx || sy < (long) vy
            || sx >= (long) vx + (long) vw || sy >= (long) vy + (long) vh) {
        return FALSE;
    }
    double fx = ((double) (sx - vx) * 65535.0) / (double) (vw - 1);
    double fy = ((double) (sy - vy) * 65535.0) / (double) (vh - 1);
    *nx = (long) (fx >= 0 ? fx + 0.5 : fx - 0.5);
    *ny = (long) (fy >= 0 ? fy + 0.5 : fy - 0.5);
    return TRUE;
}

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
    mockInitKnobs();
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
    }

    /* v4.1.0: match the Minecraft window's pixel space BEFORE any
     * DPI-dependent geometry work happens (the verified, readback-backed
     * selection - see the DPI module above). A descriptive mismatch is
     * reported through the HELLO diagnostic, never silently claimed as
     * success. */
    if (g_parentPid != 0) {
        dpiInit();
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
                /* v4.1.0: the handshake carries the full DPI truth - the
                 * parent JVM value, the helper's readback, the window's
                 * effective value when the Win10 query exists, and the
                 * readback-verified match flag - so the mod's log can
                 * always tell WHICH awareness levels actually met */
                updateWindowAwareness();
                outOk("OK %s pA=%d hA=%d wA=%d matched=%d", HELPER_VERSION_S,
                        g_parentAwareness, g_helperAwareness, g_windowAwareness,
                        g_dpiMatched ? 1 : 0);
            }
#endif
        } else if (strcmp(cmd, "PING") == 0) {
            out("PONG");
        } else if (strcmp(cmd, "QUIT") == 0) {
            out("OK");
            break;
#ifdef HELPER_MOCK
        } else if (strcmp(cmd, "DIAGDPI") == 0) {
            /* mock-only: run the REAL dpiPlan decision over explicit
             * parent/window/readback values and print the verdict - the
             * DPI-selection regression (protocol_test.sh) */
            int parent = -1, window = -1, after = -1;
            int got = sscanf(line, "%*s %d %d %d", &parent, &window, &after);
            if (got < 2) {
                out("ERR ARGS");
            } else {
                int target;
                BOOL verifiable;
                dpiPlan(parent, window, &target, &verifiable);
                int readback = got >= 3 ? after : target;
                BOOL matched = verifiable && target >= 0 && readback == target;
                outOk("PLAN target=%d verifiable=%d readback=%d matched=%d",
                        target, verifiable ? 1 : 0, readback, matched ? 1 : 0);
            }
        } else if (strcmp(cmd, "DIAGNORM") == 0) {
            /* mock-only: expose the shared SendInput normalization math */
            long sx, sy, nx, ny;
            if (sscanf(line, "%*s %ld %ld", &sx, &sy) != 2) {
                out("ERR ARGS");
            } else if (normalizeAbsolute(sx, sy, &nx, &ny)) {
                outOk("N %ld %ld", nx, ny);
            } else {
                out("ERR RANGE");
            }
#endif
        } else if (strcmp(cmd, "WINRECT") == 0) {
            int x = 0, y = 0, w = 0, h = 0, mini = 0;
            /* every coordinate read here runs in the Minecraft window's own
             * awareness context when that differs from the helper process
             * default (see enterWindowContext) - mixed awareness must never
             * scale the client rect the mod aims through */
            enterWindowContext();
            BOOL ok = winRect(&x, &y, &w, &h, &mini);
            int vx = GetSystemMetrics(SM_XVIRTUALSCREEN);
            int vy = GetSystemMetrics(SM_YVIRTUALSCREEN);
            int vw = GetSystemMetrics(SM_CXVIRTUALSCREEN);
            int vh = GetSystemMetrics(SM_CYVIRTUALSCREEN);
            leaveWindowContext();
            if (ok) {
                outOk("OK %d %d %d %d %d %d %d %d %d", x, y, w, h, mini, vx, vy, vw, vh);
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
            } else {
                long ax = -1, ay = -1, px = -1, py = -1;
                enterWindowContext();
                BOOL sent = hoverScreenAbsolute(x, y, &ax, &ay, &px, &py);
                leaveWindowContext();
                if (!sent) {
                    out("ERR SEND");
                } else if (labs(ax - x) <= 1 && labs(ay - y) <= 1) {
                    /* v4.1.0: the cursor actually arrived (1 px of slack
                     * covers the 0..65535 normalization rounding) - the
                     * actual + physical positions go back for the mod's
                     * coordinate diagnostics */
                    outOk("OK %ld %ld %ld %ld", ax, ay, px, py);
                } else {
                    /* submission succeeded but the cursor is somewhere
                     * else: report BOTH points so the failure is
                     * attributable (normalization vs virtualization vs
                     * desktop layout) instead of a bare OK */
                    outOk("ERR MOVE %ld %ld %ld %ld", x, y, ax, ay);
                }
            }
        } else if (strcmp(cmd, "MSAVE") == 0) {
            long x, y;
            if (saveCursor(&x, &y)) out("OK");
            else out("ERR CURSOR");
        } else if (strcmp(cmd, "MREST") == 0) {
            if (!g_cursorSaved) {
                out("ERR NOSAVE");
            } else if (restoreCursor(g_savedCursor.x, g_savedCursor.y)) {
                out("OK");
            } else {
                out("ERR CURSOR");
            }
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
        } else if (strcmp(cmd, "MCHORD") == 0) {
            /* v4.2.0: MCHORD <modVk> <keyVk> -> OK - hold the modifier,
             * tap the key, release the modifier. The vanilla Ctrl+Q
             * whole-stack drop as ONE real input chord. The modifier
             * stays down ~40 ms after the key's WM_KEYUP so the client
             * tick that drains the key press (keyBindDrop.isPressed())
             * reads the modifier as still held (GuiScreen.isCtrlKeyDown
             * polls the keyboard state). A failed key post releases the
             * modifier again - a stuck Ctrl would break every later
             * keypress of the session. */
            char modStr[64], keyStr[64];
            if (sscanf(line, "%*s %63s %63s", modStr, keyStr) != 2) {
                out("ERR ARGS");
            } else {
                unsigned long modVk = strtoul(modStr, NULL, 0);
                unsigned long keyVk = strtoul(keyStr, NULL, 0);
                if (modVk == 0 || modVk > 0xFE || keyVk == 0 || keyVk > 0xFE
                        || modVk == keyVk) {
                    out("ERR VK");
                } else if (postKey(modVk, 0)) {
                    doSleep(10);
                    if (postKey(keyVk, 0)) {
                        doSleep(18);
                        if (postKey(keyVk, 1)) {
                            doSleep(40);
                            if (postKey(modVk, 1)) {
                                out("OK");
                            } else {
                                out("ERR SEND");
                            }
                        } else {
                            postKey(modVk, 1); /* never leave the modifier down */
                            out("ERR SEND");
                        }
                    } else {
                        postKey(modVk, 1); /* never leave the modifier down */
                        out("ERR SEND");
                    }
                } else {
                    out("ERR SEND");
                }
            }
        } else if (strcmp(cmd, "MBTN") == 0) {
            /* v4.3.0: MBTN <L|R|M> <1|0> -> OK - press or release a mouse
             * button with SendInput (see sendMouseButton for the
             * foreground/focus discipline). A DOWN refused by the focus
             * check answers ERR FOCUS; every other failure is ERR SEND
             * (dead window / SendInput failure). */
            char btnStr[8], stStr[8];
            if (sscanf(line, "%*s %7s %7s", btnStr, stStr) != 2) {
                out("ERR ARGS");
            } else {
                DWORD down = 0, up = 0;
                if (btnStr[1] == '\0') {
                    char b = btnStr[0] == 'L' || btnStr[0] == 'l' ? 'L'
                           : btnStr[0] == 'R' || btnStr[0] == 'r' ? 'R'
                           : btnStr[0] == 'M' || btnStr[0] == 'm' ? 'M' : 0;
                    if (b == 'L') {
                        down = MOUSEEVENTF_LEFTDOWN;
                        up = MOUSEEVENTF_LEFTUP;
                    } else if (b == 'R') {
                        down = MOUSEEVENTF_RIGHTDOWN;
                        up = MOUSEEVENTF_RIGHTUP;
                    } else if (b == 'M') {
                        down = MOUSEEVENTF_MIDDLEDOWN;
                        up = MOUSEEVENTF_MIDDLEUP;
                    }
                }
                int isDown = stStr[1] == '\0'
                        ? (stStr[0] == '1' ? 1 : stStr[0] == '0' ? 0 : -1) : -1;
                if (down == 0 || isDown < 0) {
                    out("ERR ARGS");
                } else {
                    BOOL focusRefused = FALSE;
                    if (sendMouseButton(isDown ? down : up, isDown,
                                        &focusRefused)) {
                        out("OK");
                    } else {
                        out(focusRefused ? "ERR FOCUS" : "ERR SEND");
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
