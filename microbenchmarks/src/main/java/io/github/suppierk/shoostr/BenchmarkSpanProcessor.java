package io.github.suppierk.shoostr;

import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SdkTracerProviderBuilder;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;

/** Activates SDK sampling without exporting spans or taking snapshots in timed operations. */
final class BenchmarkSpanProcessor implements SpanProcessor {
  /** Creates the processor owned by the trial provider. */
  private BenchmarkSpanProcessor() {}

  /**
   * Creates the provider that the trial closes after measurement.
   *
   * @param sampler trial sampling policy
   * @return trial-owned provider
   */
  static SdkTracerProvider provider(Sampler sampler) {
    return providerProperties(sampler).build();
  }

  /**
   * Configures a real SDK tracer. Without a processor the SDK returns a no-op tracer.
   *
   * @param sampler trial sampling policy
   * @return configured builder
   */
  private static SdkTracerProviderBuilder providerProperties(Sampler sampler) {
    return SdkTracerProvider.builder()
        .setSampler(sampler)
        .addSpanProcessor(new BenchmarkSpanProcessor());
  }

  /** {@inheritDoc} */
  @Override
  public boolean isStartRequired() {
    return false;
  }

  /** {@inheritDoc} */
  @Override
  public void onStart(Context parentContext, ReadWriteSpan span) {
    // No start processing in this fixture.
  }

  /** {@inheritDoc} */
  @Override
  public boolean isEndRequired() {
    return false;
  }

  /** {@inheritDoc} */
  @Override
  public void onEnd(ReadableSpan span) {
    // No end processing in this fixture.
  }
}
