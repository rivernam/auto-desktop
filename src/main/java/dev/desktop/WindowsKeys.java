package dev.desktop;

/** Maps a named protocol key to Windows SendInput metadata. */
final class WindowsKeys {
    static final int VK_TAB = 0x09, VK_RETURN = 0x0D, VK_SHIFT = 0x10, VK_CONTROL = 0x11,
            VK_MENU = 0x12, VK_ESCAPE = 0x1B;

    static int virtualKey(InputKeys.Key key) {
        String name = key.name;
        if (name.length() == 1) return name.charAt(0);
        if (name.charAt(0) == 'F') return 0x6F + Integer.parseInt(name.substring(1));
        if (name.startsWith("NumPad")) return 0x60 + (name.charAt(6) - '0');
        switch (name) {
            case "Enter": return VK_RETURN;
            case "Tab": return VK_TAB;
            case "Escape": return VK_ESCAPE;
            case "Space": return 0x20;
            case "Backspace": return 0x08;
            case "Delete": return 0x2E;
            case "Insert": return 0x2D;
            case "Home": return 0x24;
            case "End": return 0x23;
            case "PageUp": return 0x21;
            case "PageDown": return 0x22;
            case "Left": return 0x25;
            case "Up": return 0x26;
            case "Right": return 0x27;
            case "Down": return 0x28;
            case "Apps": return 0x5D;
            case "Multiply": return 0x6A;
            case "Add": return 0x6B;
            case "Subtract": return 0x6D;
            case "Decimal": return 0x6E;
            case "Divide": return 0x6F;
            case "Shift": return VK_SHIFT;
            case "Ctrl": return VK_CONTROL;
            case "Alt": return VK_MENU;
            default: throw new IllegalArgumentException("Unknown key.");
        }
    }

    static boolean extended(InputKeys.Key key) {
        switch (key.name) {
            case "Delete":
            case "Insert":
            case "Home":
            case "End":
            case "PageUp":
            case "PageDown":
            case "Left":
            case "Up":
            case "Right":
            case "Down":
            case "Apps":
            case "Divide":
                return true;
            default:
                return false;
        }
    }

    private WindowsKeys() {}
}
