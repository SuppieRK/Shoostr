package io.github.suppierk.shoostr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class FileDownloadBenchmarkTest {
  @ParameterizedTest
  @ValueSource(ints = {1024, 65536})
  void selectsFreshHeadersAndCompletesRepeatedTransfers(int bytes) throws Exception {
    var benchmark = new FileDownloadBenchmark();
    benchmark.bytes = bytes;
    benchmark.setup();

    try {
      var staged = benchmark.select();
      assertEquals(Integer.toString(bytes), staged.header("Content-Length"));
      var tag = staged.header("ETag");
      assertNotNull(tag);
      staged.setHeader("ETag", "\"override\"");
      assertEquals(tag, benchmark.select().header("ETag"));

      assertEquals(bytes, benchmark.transfer());
      assertEquals(bytes, benchmark.transfer());
    } finally {
      benchmark.close();
    }
  }
}
