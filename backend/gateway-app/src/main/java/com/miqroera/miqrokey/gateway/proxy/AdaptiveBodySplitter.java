package com.miqroera.miqrokey.gateway.proxy;

import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferFactory;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.MonoSink;
import reactor.util.context.Context;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Single-subscription adaptive body splitter for ADR-0031 D5:
 * <ul>
 * <li>If total body length &le; {@code bufferThresholdBytes}, emits
 * {@link Buffered} (Path A: full buffered inspection, caching,
 * breakpoints).</li>
 * <li>The instant a chunk pushes total length past
 * {@code bufferThresholdBytes}, emits {@link Streaming} (Path B: prefix bytes +
 * backpressured zero-copy remainder {@link Flux} bounded by
 * {@code maxStreamingBytes}).</li>
 * </ul>
 * Never subscribes twice to the source {@link Flux} and releases every retained
 * {@link DataBuffer} on completion, error, or cancel.
 */
final class AdaptiveBodySplitter {

    sealed interface BodyPlan permits Buffered, Streaming {
    }

    record Buffered(byte[] bytes) implements BodyPlan {
    }

    record Streaming(byte[] prefixBytes, Flux<DataBuffer> body) implements BodyPlan {
    }

    private AdaptiveBodySplitter() {
    }

    static Mono<BodyPlan> read(Flux<DataBuffer> source, DataBufferFactory bufferFactory, int bufferThresholdBytes,
            long maxStreamingBytes, int prefixInspectionBytes) {
        return Mono.create(sink -> source.subscribe(new SplitterSubscriber(sink, bufferFactory, bufferThresholdBytes,
                maxStreamingBytes, prefixInspectionBytes)));
    }

    private static final class SplitterSubscriber implements CoreSubscriber<DataBuffer> {

        private final MonoSink<BodyPlan> sink;
        private final DataBufferFactory bufferFactory;
        private final int bufferThresholdBytes;
        private final long maxStreamingBytes;
        private final int prefixInspectionBytes;

        private final ByteArrayOutputStream prefixOut = new ByteArrayOutputStream();
        private final AtomicLong totalBytes = new AtomicLong();
        private final AtomicBoolean switched = new AtomicBoolean(false);
        private final AtomicBoolean terminated = new AtomicBoolean(false);
        private final AtomicReference<Subscription> upstreamRef = new AtomicReference<>();
        private final AtomicReference<Subscriber<? super DataBuffer>> downstreamRef = new AtomicReference<>();
        private final AtomicReference<DataBuffer> pendingFirst = new AtomicReference<>();
        private final AtomicBoolean pendingComplete = new AtomicBoolean(false);
        private final AtomicReference<Throwable> pendingError = new AtomicReference<>();

        private SplitterSubscriber(MonoSink<BodyPlan> sink, DataBufferFactory bufferFactory, int bufferThresholdBytes,
                long maxStreamingBytes, int prefixInspectionBytes) {
            this.sink = sink;
            this.bufferFactory = bufferFactory;
            this.bufferThresholdBytes = bufferThresholdBytes;
            this.maxStreamingBytes = maxStreamingBytes;
            this.prefixInspectionBytes = Math.max(1, prefixInspectionBytes);
        }

        @Override
        public Context currentContext() {
            return Context.of(sink.contextView());
        }

        @Override
        public void onSubscribe(Subscription s) {
            if (!upstreamRef.compareAndSet(null, s)) {
                s.cancel();
                return;
            }
            sink.onCancel(() -> {
                if (!switched.get()) {
                    s.cancel();
                    releasePending();
                }
            });
            s.request(1);
        }

        @Override
        public void onNext(DataBuffer buffer) {
            if (terminated.get()) {
                DataBufferUtils.release(buffer);
                return;
            }
            int chunkLen = buffer.readableByteCount();
            long newTotal = totalBytes.addAndGet(chunkLen);

            if (!switched.get()) {
                if (newTotal <= bufferThresholdBytes) {
                    byte[] chunk = new byte[chunkLen];
                    buffer.read(chunk);
                    DataBufferUtils.release(buffer);
                    prefixOut.writeBytes(chunk);
                    upstreamRef.get().request(1);
                    return;
                }
                if (newTotal > maxStreamingBytes) {
                    DataBufferUtils.release(buffer);
                    terminated.set(true);
                    upstreamRef.get().cancel();
                    sink.error(new DataBufferLimitException(
                            "Request body exceeds streaming limit of " + maxStreamingBytes + " bytes"));
                    return;
                }
                byte[] prefix = prefixOut.toByteArray();
                prefixOut.reset();
                byte[] inspectWindow = buildInspectWindow(prefix, buffer);
                switched.set(true);
                pendingFirst.set(buffer);
                Flux<DataBuffer> streamFlux = prefix.length == 0
                        ? new RemainderFlux()
                        : Flux.concat(Mono.fromSupplier(() -> bufferFactory.wrap(prefix)), new RemainderFlux());
                sink.success(new Streaming(inspectWindow, streamFlux));
                return;
            }

            if (newTotal > maxStreamingBytes) {
                DataBufferUtils.release(buffer);
                terminated.set(true);
                upstreamRef.get().cancel();
                DataBufferLimitException limitEx = new DataBufferLimitException(
                        "Request body exceeds streaming limit of " + maxStreamingBytes + " bytes");
                Subscriber<? super DataBuffer> downstream = downstreamRef.get();
                if (downstream != null) {
                    downstream.onError(limitEx);
                } else {
                    pendingError.set(limitEx);
                }
                return;
            }

            Subscriber<? super DataBuffer> downstream = downstreamRef.get();
            if (downstream != null) {
                downstream.onNext(buffer);
            } else {
                // Defensive fallback; upstream is paused until downstream subscribes.
                DataBufferUtils.release(buffer);
            }
        }

        @Override
        public void onError(Throwable t) {
            if (!terminated.compareAndSet(false, true)) {
                return;
            }
            if (!switched.get()) {
                releasePending();
                sink.error(t);
                return;
            }
            Subscriber<? super DataBuffer> downstream = downstreamRef.get();
            if (downstream != null) {
                downstream.onError(t);
            } else {
                pendingError.set(t);
            }
        }

        @Override
        public void onComplete() {
            if (!terminated.compareAndSet(false, true)) {
                return;
            }
            if (!switched.get()) {
                byte[] full = prefixOut.toByteArray();
                prefixOut.reset();
                sink.success(new Buffered(full));
                return;
            }
            Subscriber<? super DataBuffer> downstream = downstreamRef.get();
            if (downstream != null) {
                downstream.onComplete();
            } else {
                pendingComplete.set(true);
            }
        }

        private byte[] buildInspectWindow(byte[] prefix, DataBuffer triggeringBuffer) {
            if (prefix.length >= prefixInspectionBytes) {
                byte[] slice = new byte[prefixInspectionBytes];
                System.arraycopy(prefix, 0, slice, 0, prefixInspectionBytes);
                return slice;
            }
            int need = Math.min(prefixInspectionBytes - prefix.length, triggeringBuffer.readableByteCount());
            byte[] combined = new byte[prefix.length + need];
            System.arraycopy(prefix, 0, combined, 0, prefix.length);
            int savedPos = triggeringBuffer.readPosition();
            triggeringBuffer.read(combined, prefix.length, need);
            triggeringBuffer.readPosition(savedPos);
            return combined;
        }

        private void releasePending() {
            DataBuffer buf = pendingFirst.getAndSet(null);
            if (buf != null) {
                DataBufferUtils.release(buf);
            }
        }

        private final class RemainderFlux extends Flux<DataBuffer> {

            @Override
            public void subscribe(CoreSubscriber<? super DataBuffer> actual) {
                if (!downstreamRef.compareAndSet(null, actual)) {
                    actual.onError(new IllegalStateException("Streaming body supports a single subscriber"));
                    return;
                }
                actual.onSubscribe(new Subscription() {
                    private final AtomicBoolean cancelled = new AtomicBoolean(false);

                    @Override
                    public void request(long n) {
                        if (n <= 0 || cancelled.get()) {
                            return;
                        }
                        DataBuffer first = pendingFirst.getAndSet(null);
                        if (first != null) {
                            actual.onNext(first);
                            if (cancelled.get()) {
                                return;
                            }
                            if (pendingError.get() != null) {
                                actual.onError(pendingError.get());
                                return;
                            }
                            if (pendingComplete.get()) {
                                actual.onComplete();
                                return;
                            }
                            if (n == 1) {
                                return;
                            }
                            upstreamRef.get().request(n == Long.MAX_VALUE ? Long.MAX_VALUE : n - 1);
                            return;
                        }
                        if (pendingError.get() != null) {
                            actual.onError(pendingError.get());
                            return;
                        }
                        if (pendingComplete.get()) {
                            actual.onComplete();
                            return;
                        }
                        Subscription upstream = upstreamRef.get();
                        if (upstream != null) {
                            upstream.request(n);
                        }
                    }

                    @Override
                    public void cancel() {
                        if (cancelled.compareAndSet(false, true)) {
                            terminated.set(true);
                            releasePending();
                            Subscription upstream = upstreamRef.get();
                            if (upstream != null) {
                                upstream.cancel();
                            }
                        }
                    }
                });
            }
        }
    }
}
