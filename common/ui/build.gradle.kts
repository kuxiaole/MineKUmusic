// 共用界面：播放器窗口、歌词、Song card、灵动岛。只通过 Gfx / Platform 接口画东西。
dependencies {
    "api"(project(":core"))
    "testImplementation"("junit:junit:4.13.2")
    "testImplementation"("com.google.code.gson:gson:2.2.4")
    "testImplementation"("com.google.zxing:core:3.3.3")
    "testImplementation"("org.apache.logging.log4j:log4j-api:2.17.2")
}
