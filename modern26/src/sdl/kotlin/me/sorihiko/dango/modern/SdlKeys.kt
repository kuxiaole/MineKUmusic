package me.sorihiko.dango.modern

/**
 * GLFW 键码和 SDL 键位编号（scancode，就是原版 InputConstants.KEY_* 的数值）互相转换。
 * 共用代码和设置文件里用的都是 GLFW 键码（再往前是 1.8.9 的统一键码，见 KeyMap），只有 26.3 起要换成 SDL 的。
 */
internal object SdlKeys {
    private val toSdl = HashMap<Int, Int>()
    private val toGlfw = HashMap<Int, Int>()

    private fun map(glfw: Int, sdl: Int) {
        toSdl[glfw] = sdl
        toGlfw[sdl] = glfw
    }

    init {
        for (i in 0..25) map(GlfwKeys.GLFW_KEY_A + i, 4 + i)                 // A-Z
        for (i in 1..9) map(GlfwKeys.GLFW_KEY_0 + i, 29 + i)                 // 1-9
        map(GlfwKeys.GLFW_KEY_0, 39)
        map(GlfwKeys.GLFW_KEY_ENTER, 40)
        map(GlfwKeys.GLFW_KEY_ESCAPE, 41)
        map(GlfwKeys.GLFW_KEY_BACKSPACE, 42)
        map(GlfwKeys.GLFW_KEY_TAB, 43)
        map(GlfwKeys.GLFW_KEY_SPACE, 44)
        map(GlfwKeys.GLFW_KEY_MINUS, 45)
        map(GlfwKeys.GLFW_KEY_EQUAL, 46)
        map(GlfwKeys.GLFW_KEY_LEFT_BRACKET, 47)
        map(GlfwKeys.GLFW_KEY_RIGHT_BRACKET, 48)
        map(GlfwKeys.GLFW_KEY_BACKSLASH, 49)
        map(GlfwKeys.GLFW_KEY_SEMICOLON, 51)
        map(GlfwKeys.GLFW_KEY_APOSTROPHE, 52)
        map(GlfwKeys.GLFW_KEY_GRAVE_ACCENT, 53)
        map(GlfwKeys.GLFW_KEY_COMMA, 54)
        map(GlfwKeys.GLFW_KEY_PERIOD, 55)
        map(GlfwKeys.GLFW_KEY_SLASH, 56)
        map(GlfwKeys.GLFW_KEY_CAPS_LOCK, 57)
        for (i in 0..11) map(GlfwKeys.GLFW_KEY_F1 + i, 58 + i)               // F1-F12
        map(GlfwKeys.GLFW_KEY_PRINT_SCREEN, 70)
        map(GlfwKeys.GLFW_KEY_SCROLL_LOCK, 71)
        map(GlfwKeys.GLFW_KEY_PAUSE, 72)
        map(GlfwKeys.GLFW_KEY_INSERT, 73)
        map(GlfwKeys.GLFW_KEY_HOME, 74)
        map(GlfwKeys.GLFW_KEY_PAGE_UP, 75)
        map(GlfwKeys.GLFW_KEY_DELETE, 76)
        map(GlfwKeys.GLFW_KEY_END, 77)
        map(GlfwKeys.GLFW_KEY_PAGE_DOWN, 78)
        map(GlfwKeys.GLFW_KEY_RIGHT, 79)
        map(GlfwKeys.GLFW_KEY_LEFT, 80)
        map(GlfwKeys.GLFW_KEY_DOWN, 81)
        map(GlfwKeys.GLFW_KEY_UP, 82)
        map(GlfwKeys.GLFW_KEY_NUM_LOCK, 83)
        map(GlfwKeys.GLFW_KEY_KP_DIVIDE, 84)
        map(GlfwKeys.GLFW_KEY_KP_MULTIPLY, 85)
        map(GlfwKeys.GLFW_KEY_KP_SUBTRACT, 86)
        map(GlfwKeys.GLFW_KEY_KP_ADD, 87)
        map(GlfwKeys.GLFW_KEY_KP_ENTER, 88)
        for (i in 1..9) map(GlfwKeys.GLFW_KEY_KP_0 + i, 88 + i)              // 小键盘 1-9
        map(GlfwKeys.GLFW_KEY_KP_0, 98)
        map(GlfwKeys.GLFW_KEY_KP_DECIMAL, 99)
        map(GlfwKeys.GLFW_KEY_MENU, 101)
        map(GlfwKeys.GLFW_KEY_KP_EQUAL, 103)
        for (i in 0..11) map(GlfwKeys.GLFW_KEY_F13 + i, 104 + i)             // F13-F24
        map(GlfwKeys.GLFW_KEY_LEFT_CONTROL, 224)
        map(GlfwKeys.GLFW_KEY_LEFT_SHIFT, 225)
        map(GlfwKeys.GLFW_KEY_LEFT_ALT, 226)
        map(GlfwKeys.GLFW_KEY_LEFT_SUPER, 227)
        map(GlfwKeys.GLFW_KEY_RIGHT_CONTROL, 228)
        map(GlfwKeys.GLFW_KEY_RIGHT_SHIFT, 229)
        map(GlfwKeys.GLFW_KEY_RIGHT_ALT, 230)
        map(GlfwKeys.GLFW_KEY_RIGHT_SUPER, 231)
    }

    /** GLFW → SDL；没有对应的键返回 -1 */
    fun fromGlfw(glfw: Int): Int = toSdl[glfw] ?: -1

    /** SDL → GLFW；没有对应的键返回 -1 */
    fun toGlfw(sdl: Int): Int = toGlfw[sdl] ?: -1
}
