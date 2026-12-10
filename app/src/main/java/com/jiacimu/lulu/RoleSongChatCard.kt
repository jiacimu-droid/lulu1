package com.jiacimu.lulu

/** Identifies one saved performance, not a path, URL or "latest". */
internal object RoleSongChatCard {
    private const val PREFIX = "[原创歌曲:"
    private const val ID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    private val files = Regex("$ID(?:[.]mp3|_role_[0-9a-f]{12}(?:_expressive|_seedvc_v1)?[.]wav)")
    fun validFileName(fileName: String): Boolean = files.matches(fileName)
    fun encode(fileName: String): String {
        require(validFileName(fileName)) { "无效的已保存歌曲引用" }
        return "$PREFIX$fileName]"
    }
    fun fileName(content: String): String? =
        if (!content.startsWith(PREFIX) || !content.endsWith("]")) null
        else content.substring(PREFIX.length, content.length - 1).takeIf(::validFileName)
}
