package org.libdbm.compress.support;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The shared test support works before any codec depends on it. */
class SupportTests {

    @Test
    void testTheCorpusListsAndReadsItsFiles() {
        final var names = Corpus.names();
        assertTrue(names.contains("canterbury/alice29.txt"));
        assertTrue(names.contains("large/bible.txt"));
        assertEquals(148_481, Corpus.read("canterbury/alice29.txt").length);
    }

    @Test
    void testTheEdgeCasesAreNamedInOrder() {
        assertEquals(List.of("empty", "single byte", "all zeros", "incompressible", "all byte values",
                "large repetitive"), List.copyOf(Corpus.edges().keySet()));
    }

    @Test
    void testPagesReadsTheParquetFixtures() {
        final var raw = Pages.read(Corpus.fixture("parquet/lz4_raw_compressed.parquet"));
        assertFalse(raw.isEmpty());
        // Parquet codec 7 is LZ4_RAW.
        assertTrue(raw.stream().allMatch(page -> page.codec() == 7));
        final var hadoop = Pages.read(Corpus.fixture("parquet/hadoop_lz4_compressed.parquet"));
        assertTrue(hadoop.stream().allMatch(page -> page.codec() == 5));
    }

    @Test
    void testAircompressorRoundTrips() {
        final var input = Corpus.read("canterbury/alice29.txt");
        for (final var codec : Aircompressor.values()) {
            assertArrayEquals(input, codec.decompress(codec.compress(input), input.length), codec.name());
        }
    }

    @Test
    @Tag("interop")
    void testToolsRunGzipBothWays() {
        Tools.require("gzip");
        final var input = Corpus.read("canterbury/alice29.txt");
        final var compressed = Tools.run(input, "gzip", "-c");
        assertArrayEquals(input, Tools.run(compressed, "gzip", "-d", "-c"));
    }
}
