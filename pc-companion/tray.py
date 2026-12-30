"""A minimal Windows tray icon (Win32 through ctypes, no dependencies). Used by deck.py."""
import ctypes
from ctypes import wintypes as w

user32 = ctypes.WinDLL("user32", use_last_error=True)
shell32 = ctypes.WinDLL("shell32", use_last_error=True)
kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)

LRESULT = ctypes.c_ssize_t
WNDPROC = ctypes.WINFUNCTYPE(LRESULT, w.HWND, w.UINT, w.WPARAM, w.LPARAM)
WM_DESTROY, WM_CLOSE, WM_TIMER, WM_TRAY = 0x02, 0x10, 0x113, 0x8001
WM_LBUTTONUP, WM_RBUTTONUP = 0x202, 0x205
NIM_ADD, NIM_MODIFY, NIM_DELETE = 0, 1, 2
NIF_MESSAGE, NIF_ICON, NIF_TIP, NIF_INFO = 1, 2, 4, 16


class WNDCLASS(ctypes.Structure):
    _fields_ = [("style", w.UINT), ("lpfnWndProc", WNDPROC), ("cbClsExtra", ctypes.c_int),
                ("cbWndExtra", ctypes.c_int), ("hInstance", w.HINSTANCE), ("hIcon", w.HICON),
                ("hCursor", w.HANDLE), ("hbrBackground", w.HBRUSH), ("lpszMenuName", w.LPCWSTR),
                ("lpszClassName", w.LPCWSTR)]


class NOTIFYICONDATA(ctypes.Structure):
    _fields_ = [("cbSize", w.DWORD), ("hWnd", w.HWND), ("uID", w.UINT), ("uFlags", w.UINT),
                ("uCallbackMessage", w.UINT), ("hIcon", w.HICON), ("szTip", w.WCHAR * 128),
                ("dwState", w.DWORD), ("dwStateMask", w.DWORD), ("szInfo", w.WCHAR * 256),
                ("uVersion", w.UINT), ("szInfoTitle", w.WCHAR * 64), ("dwInfoFlags", w.DWORD),
                ("guidItem", ctypes.c_byte * 16), ("hBalloonIcon", w.HICON)]


def _sig(fn, res, *args):
    fn.restype, fn.argtypes = res, args


_sig(user32.DefWindowProcW, LRESULT, w.HWND, w.UINT, w.WPARAM, w.LPARAM)
_sig(user32.RegisterClassW, w.ATOM, ctypes.POINTER(WNDCLASS))
_sig(user32.CreateWindowExW, w.HWND, w.DWORD, w.LPCWSTR, w.LPCWSTR, w.DWORD, ctypes.c_int, ctypes.c_int,
     ctypes.c_int, ctypes.c_int, w.HWND, w.HMENU, w.HINSTANCE, w.LPVOID)
_sig(user32.DestroyWindow, w.BOOL, w.HWND)
_sig(user32.LoadImageW, w.HANDLE, w.HINSTANCE, w.LPCWSTR, w.UINT, ctypes.c_int, ctypes.c_int, w.UINT)
_sig(user32.LoadIconW, w.HICON, w.HINSTANCE, w.LPVOID)
_sig(user32.CreatePopupMenu, w.HMENU)
_sig(user32.DestroyMenu, w.BOOL, w.HMENU)
_sig(user32.AppendMenuW, w.BOOL, w.HMENU, w.UINT, ctypes.c_size_t, w.LPCWSTR)
_sig(user32.TrackPopupMenu, w.BOOL, w.HMENU, w.UINT, ctypes.c_int, ctypes.c_int, ctypes.c_int, w.HWND, w.LPVOID)
_sig(user32.SetForegroundWindow, w.BOOL, w.HWND)
_sig(user32.PostMessageW, w.BOOL, w.HWND, w.UINT, w.WPARAM, w.LPARAM)
_sig(user32.SetTimer, ctypes.c_size_t, w.HWND, ctypes.c_size_t, w.UINT, w.LPVOID)
_sig(user32.GetMessageW, ctypes.c_int, ctypes.POINTER(w.MSG), w.HWND, w.UINT, w.UINT)
_sig(user32.DispatchMessageW, LRESULT, ctypes.POINTER(w.MSG))
_sig(user32.MessageBoxW, ctypes.c_int, w.HWND, w.LPCWSTR, w.LPCWSTR, w.UINT)
_sig(shell32.Shell_NotifyIconW, w.BOOL, w.DWORD, ctypes.POINTER(NOTIFYICONDATA))
_sig(kernel32.GetModuleHandleW, w.HMODULE, w.LPCWSTR)


def message(title, text):
    user32.MessageBoxW(None, text, title, 0x40)


def run(title, icon, status, items, hello=None):
    """Shows the icon and blocks until an item asks to close.

    items: (label, action, checked). action() returning True closes the tray;
    checked() draws a tick when true. status() is the first, greyed-out line and the tooltip.
    """
    inst = kernel32.GetModuleHandleW(None)
    hicon = user32.LoadImageW(None, str(icon), 1, 0, 0, 0x10 | 0x40) or user32.LoadIconW(None, 32512)
    taskbar_created = user32.RegisterWindowMessageW("TaskbarCreated")
    nid = NOTIFYICONDATA()
    nid.cbSize, nid.uID, nid.uCallbackMessage, nid.hIcon = ctypes.sizeof(nid), 1, WM_TRAY, hicon
    last = [None]

    def notify(op, info=None):
        nid.uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP
        nid.szTip = ("%s\n%s" % (title, status()))[:127]
        if info:
            nid.uFlags |= NIF_INFO
            nid.szInfo, nid.szInfoTitle, nid.dwInfoFlags = info[:255], title[:63], 1
        return shell32.Shell_NotifyIconW(op, ctypes.byref(nid))

    def menu(hwnd):
        m = user32.CreatePopupMenu()
        user32.AppendMenuW(m, 0x2, 0, status())       # MF_DISABLED
        user32.AppendMenuW(m, 0x800, 0, None)         # MF_SEPARATOR
        for i, (label, _, checked) in enumerate(items):
            user32.AppendMenuW(m, 0x8 if checked and checked() else 0, i + 1, label)
        pt = w.POINT()
        user32.GetCursorPos(ctypes.byref(pt))
        user32.SetForegroundWindow(hwnd)              # otherwise the menu won't close on click-away
        pick = user32.TrackPopupMenu(m, 0x100 | 0x20 | 0x2, pt.x, pt.y, 0, hwnd, None)
        user32.DestroyMenu(m)
        if pick:
            try:
                if items[pick - 1][1]():
                    user32.DestroyWindow(hwnd)
            except Exception as e:
                message(title, str(e))

    def proc(hwnd, msg, wp, lp):
        if msg == WM_TRAY and lp in (WM_LBUTTONUP, WM_RBUTTONUP):
            menu(hwnd)
            return 0
        if msg == WM_TIMER:
            s = status()
            if s != last[0]:
                last[0] = s
                if not notify(NIM_MODIFY):
                    last[0] = None if not notify(NIM_ADD) else s  # at sign-in the taskbar may not be up yet
            return 0
        if msg == taskbar_created:                    # Explorer restarted
            notify(NIM_ADD)
            return 0
        if msg == WM_DESTROY:
            shell32.Shell_NotifyIconW(NIM_DELETE, ctypes.byref(nid))
            user32.PostQuitMessage(0)
            return 0
        return user32.DefWindowProcW(hwnd, msg, wp, lp)

    wc = WNDCLASS()
    wc.lpfnWndProc, wc.hInstance, wc.lpszClassName = WNDPROC(proc), inst, "DotStandbyDeckTray"
    user32.RegisterClassW(ctypes.byref(wc))
    hwnd = user32.CreateWindowExW(0, wc.lpszClassName, title, 0, 0, 0, 0, 0, None, None, inst, None)
    if not hwnd:
        raise ctypes.WinError(ctypes.get_last_error())
    nid.hWnd = hwnd
    notify(NIM_ADD, hello)
    user32.SetTimer(hwnd, 1, 2000, None)
    msg = w.MSG()
    while user32.GetMessageW(ctypes.byref(msg), None, 0, 0) > 0:
        user32.DispatchMessageW(ctypes.byref(msg))
