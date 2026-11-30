package com.trendpilot.shortbook;

import java.time.LocalDate;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;

/** DefiLlama 免费数据集（defillama-datasets.llama.fi）：解锁总索引 + 单个协议的 emissions 文件。取不到时抛异常。 */
public interface UnlockSource {

    /** 索引里的一个代币：协议 slug、符号、当前流通量，以及窗口内每个 cliff 解锁日的解锁量。 */
    record IndexEntry(String slug, String geckoId, String symbol, double circSupply, List<IndexCliff> cliffs) {
    }

    record IndexCliff(LocalDate day, double tokens) {
    }

    /** 解锁总索引（一个文件，流式解析）；只保留 [from, to] 内的 cliff。 */
    List<IndexEntry> index(LocalDate from, LocalDate to);

    /** 单个协议的 emissions 文件（defillama-datasets.llama.fi/emissions/&lt;slug&gt;）。 */
    JsonNode protocol(String slug);
}
