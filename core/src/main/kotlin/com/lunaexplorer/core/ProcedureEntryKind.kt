package com.lunaexplorer.core

enum class ProcedureEntryKind(val label: String, private vararg val kinds: FileKind) {
    FILES("Files"),
    FOLDERS("Folders"),
    ALL("Files and folders"),
    MEDIA("Media files", FileKind.IMAGE, FileKind.VIDEO, FileKind.AUDIO),
    IMAGES("Images", FileKind.IMAGE),
    VIDEOS("Videos", FileKind.VIDEO),
    AUDIO("Audio", FileKind.AUDIO),
    DOCUMENTS("Documents", FileKind.PDF, FileKind.WORD, FileKind.SHEET, FileKind.SLIDES, FileKind.EBOOK, FileKind.TEXT),
    PDF("PDFs", FileKind.PDF),
    WORD("Word documents", FileKind.WORD),
    SPREADSHEETS("Spreadsheets", FileKind.SHEET),
    PRESENTATIONS("Presentations", FileKind.SLIDES),
    EBOOKS("Ebooks", FileKind.EBOOK),
    TEXT("Text files", FileKind.TEXT),
    CODE("Code", FileKind.CODE),
    DATA("Data files", FileKind.DATA),
    SHELL("Shell scripts", FileKind.SHELL),
    DATABASES("Databases", FileKind.DATABASE),
    FONTS("Fonts", FileKind.FONT),
    SUBTITLES("Subtitles", FileKind.SUBTITLE),
    CERTIFICATES("Certificates", FileKind.CERTIFICATE),
    VAULTS("Vaults", FileKind.VAULT),
    DISK_IMAGES("Disk images", FileKind.DISK),
    PACKAGES("App packages", FileKind.PACKAGE),
    LINKS("Links"),
    ARCHIVES("Archives", FileKind.ARCHIVE),
    OTHER("Other files", FileKind.OTHER);

    fun matches(entry: Entry): Boolean = when (this) {
        FILES -> !entry.directory
        FOLDERS -> entry.directory
        LINKS -> entry.link || entry.mimeType == "inode/symlink"
        ALL -> true
        else -> entry.fileKind in kinds
    }
}

enum class FileKind {
    FOLDER, IMAGE, VIDEO, AUDIO, PDF, WORD, SHEET, SLIDES, EBOOK, CODE, DATA, SHELL, DATABASE,
    FONT, SUBTITLE, CERTIFICATE, VAULT, DISK, PACKAGE, LINK, ARCHIVE, TEXT, OTHER,
}

private val KIND_BY_EXTENSION: Map<String, FileKind> = buildMap {
    fun all(kind: FileKind, vararg extensions: String) = extensions.forEach { put(it, kind) }
    all(FileKind.IMAGE, "jpg", "jpeg", "jpe", "jfif", "png", "apng", "gif", "webp", "bmp", "heic", "heif", "avif",
        "svg", "svgz", "tif", "tiff", "ico", "dng", "psd", "jxl", "cr2", "cr3", "nef", "arw", "orf", "raf", "rw2")
    all(FileKind.VIDEO, "mp4", "m4v", "mkv", "mov", "avi", "mpg", "mpeg", "webm", "3gp", "3g2", "m2ts", "mts",
        "flv", "wmv", "ogv", "vob", "asf")
    all(FileKind.AUDIO, "mp3", "m4a", "m4b", "flac", "aac", "ogg", "oga", "opus", "wav", "wma", "amr", "aif",
        "aiff", "alac", "mka", "mid", "midi", "ape", "ac3")
    all(FileKind.TEXT, "txt", "text", "log", "md", "markdown", "mdown", "rst", "lst", "diff", "patch", "nfo")
    all(FileKind.PDF, "pdf")
    all(FileKind.WORD, "doc", "docx", "docm", "odt", "rtf")
    all(FileKind.SHEET, "xls", "xlsx", "xlsm", "ods", "csv", "tsv")
    all(FileKind.SLIDES, "ppt", "pptx", "pptm", "pps", "ppsx", "odp")
    all(FileKind.EBOOK, "epub", "mobi", "azw", "azw3", "fb2", "djvu")
    all(FileKind.CODE, "py", "kt", "kts", "java", "rs", "go", "c", "h", "cpp", "cc", "cxx", "hpp", "hxx", "cs",
        "js", "mjs", "cjs", "ts", "jsx", "tsx", "rb", "php", "swift", "dart", "lua", "pl", "r", "m", "mm", "scala",
        "groovy", "gradle", "sql", "html", "htm", "css", "scss", "sass", "less", "vue", "svelte", "asm", "s", "zig",
        "nim", "ex", "exs", "erl", "hs", "clj", "lisp", "el", "vim")
    all(FileKind.DATA, "json", "jsonl", "yaml", "yml", "toml", "ini", "cfg", "conf", "properties", "env", "xml", "plist")
    all(FileKind.SHELL, "sh", "bash", "zsh", "fish", "ksh", "bat", "cmd", "ps1")
    all(FileKind.DATABASE, "db", "sqlite", "sqlite3", "db3")
    all(FileKind.FONT, "ttf", "otf", "ttc", "woff", "woff2")
    all(FileKind.SUBTITLE, "srt", "vtt", "ass", "ssa", "sub")
    all(FileKind.CERTIFICATE, "pem", "crt", "cer", "der", "p12", "pfx", "jks", "keystore")
    all(FileKind.VAULT, "kdbx", "kdb", "luna")
    all(FileKind.DISK, "iso", "img", "dmg")
    all(FileKind.PACKAGE, "apk", "xapk", "apks", "apkm")
    all(FileKind.ARCHIVE, "zip", "7z", "rar", "tar", "gz", "tgz", "xz", "bz2", "zst", "jar")
}

// A .ts file can be either MPEG video or TypeScript.
val Entry.fileKind: FileKind
    get() = when {
        directory -> FileKind.FOLDER
        link || mimeType == "inode/symlink" -> FileKind.LINK
        mimeType.startsWith("image/") -> FileKind.IMAGE
        mimeType.startsWith("video/") -> FileKind.VIDEO
        mimeType.startsWith("audio/") -> FileKind.AUDIO
        else -> KIND_BY_EXTENSION[name.substringAfterLast('.', "").lowercase()] ?: when {
            mimeType == "application/pdf" -> FileKind.PDF
            mimeType == "application/vnd.android.package-archive" -> FileKind.PACKAGE
            mimeType.contains("zip") -> FileKind.ARCHIVE
            mimeType.startsWith("text/") -> FileKind.TEXT
            else -> FileKind.OTHER
        }
    }
