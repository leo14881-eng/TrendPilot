package com.trendpilot.shortbook;

/** 影子做空账本的外部数据取不到或不完整：只导致"不动作"。 */
public class ShortBookDataException extends RuntimeException {

    private final boolean notFound;

    public ShortBookDataException(String message) {
        this(message, null, false);
    }

    public ShortBookDataException(String message, Throwable cause, boolean notFound) {
        super(message, cause);
        this.notFound = notFound;
    }

    /** 数据源明确说"没有这个文件"（404）：只影响这一项，不算当天数据缺失。 */
    public boolean notFound() {
        return notFound;
    }

    public ShortBookDataException(String message, Throwable cause) {
        this(message, cause, false);
    }
}
