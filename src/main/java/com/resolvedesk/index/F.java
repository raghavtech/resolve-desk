package com.resolvedesk.index;

/** Lucene field names. File records use f_* fields so keyword and vector queries can never match them. */
public final class F {
    public static final String KIND = "kind";
    public static final String KIND_CHUNK = "chunk";
    public static final String KIND_FILE = "file";
    public static final String FILE_ID = "fileId";

    public static final String PATH = "path";
    public static final String EXT = "ext";
    public static final String FILENAME = "filename";
    public static final String TITLE = "title";
    public static final String CONTENT = "content";
    public static final String VECTOR = "vector";
    public static final String CHUNK_INDEX = "chunkIndex";
    public static final String PAGE = "page";
    public static final String PAGE_END = "pageEnd";
    public static final String SECTION = "section";
    public static final String START = "start";
    public static final String END = "end";
    public static final String HASH = "hash";

    public static final String F_PATH = "f_path";
    public static final String F_PATH_LC = "f_path_lc";
    public static final String F_EXT = "f_ext";
    public static final String F_SIZE = "f_size";
    public static final String F_MTIME = "f_mtime";
    public static final String F_STATUS = "f_status";
    public static final String F_ERROR = "f_error";
    public static final String F_CHUNKS = "f_chunks";
    public static final String F_CHARS = "f_chars";
    public static final String F_PAGES = "f_pages";
    public static final String F_TRUNCATED = "f_truncated";
    public static final String F_INDEXED_AT = "f_indexedAt";

    private F() {}
}
