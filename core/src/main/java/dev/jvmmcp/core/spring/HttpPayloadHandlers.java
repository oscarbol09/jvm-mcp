package dev.jvmmcp.core.spring;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/** Shared size-limited HTTP response handling for Spring Actuator requests. */
final class HttpPayloadHandlers {

    /** Most Content-Encoding layers accepted on one response. */
    static final int MAX_CONTENT_ENCODINGS = 4;

    private static final Duration DEFAULT_DEADLINE = Duration.ofSeconds(10);

    private HttpPayloadHandlers() {}

    /**
     * Sends {@code request} and waits at most its {@link HttpRequest#timeout()} for the whole
     * response, body included.
     *
     * <p>{@code HttpRequest.Builder.timeout} only bounds the wait for response headers, so a server
     * that sends headers and then trickles the body keeps a blocking {@link HttpClient#send} call
     * waiting indefinitely. This applies the timeout to the full exchange and cancels it when the
     * deadline passes. Failures are rethrown the way {@code send} does.
     */
    static <T> HttpResponse<T> sendWithDeadline(
            HttpClient client, HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        Duration deadline = request.timeout().orElse(DEFAULT_DEADLINE);
        CompletableFuture<HttpResponse<T>> future = client.sendAsync(request, handler);
        try {
            return future.get(Math.max(1L, deadline.toMillis()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new HttpTimeoutException(
                    "Response not completed within " + deadline.toMillis() + " ms");
        } catch (InterruptedException e) {
            future.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            String message = cause.getMessage();
            if (cause instanceof IllegalArgumentException) {
                throw new IllegalArgumentException(message, cause);
            }
            if (cause instanceof ConnectException) {
                ConnectException connect = new ConnectException(message);
                connect.initCause(cause);
                throw connect;
            }
            if (cause instanceof HttpTimeoutException) {
                throw new HttpTimeoutException(message);
            }
            throw new IOException(message, cause);
        }
    }

    static HttpResponse.BodyHandler<String> limitingStringHandler(long maxBytes) {
        return responseInfo -> {
            responseInfo
                    .headers()
                    .firstValueAsLong("Content-Length")
                    .ifPresent(
                            len -> {
                                if (len > maxBytes) {
                                    throw new IllegalArgumentException(
                                            "Content-Length " + len + " exceeds limit " + maxBytes);
                                }
                            });

            List<String> encodingHeaders = responseInfo.headers().allValues("Content-Encoding");
            String encoding = encodingHeaders.isEmpty() ? null : String.join(",", encodingHeaders);
            HttpResponse.BodySubscriber<byte[]> byteSubscriber =
                    HttpResponse.BodySubscribers.ofByteArray();

            return new HttpResponse.BodySubscriber<String>() {
                private long totalReceived = 0;
                private Flow.Subscription subscription;

                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    this.subscription = subscription;
                    byteSubscriber.onSubscribe(subscription);
                }

                @Override
                public void onNext(List<ByteBuffer> item) {
                    long batchSize = 0;
                    for (ByteBuffer b : item) {
                        batchSize += b.remaining();
                    }
                    totalReceived += batchSize;

                    if (totalReceived > maxBytes) {
                        subscription.cancel();
                        byteSubscriber.onError(
                                new IOException(
                                        "Response size exceeded maximum limit of "
                                                + maxBytes
                                                + " bytes"));
                        return;
                    }
                    byteSubscriber.onNext(item);
                }

                @Override
                public void onError(Throwable throwable) {
                    byteSubscriber.onError(throwable);
                }

                @Override
                public void onComplete() {
                    byteSubscriber.onComplete();
                }

                @Override
                public CompletionStage<String> getBody() {
                    return byteSubscriber
                            .getBody()
                            .thenApply(
                                    bytes -> {
                                        try {
                                            return decodeResponseBody(bytes, encoding, maxBytes);
                                        } catch (IOException e) {
                                            throw new UncheckedIOException(e);
                                        }
                                    });
                }
            };
        };
    }

    private static String decodeResponseBody(
            byte[] bytes, String encoding, long maxUncompressedBytes) throws IOException {
        if (bytes == null || bytes.length == 0) {
            return "";
        }

        String[] encodings =
                encoding == null || encoding.isBlank() ? new String[0] : encoding.split(",", -1);
        if (encodings.length > MAX_CONTENT_ENCODINGS) {
            throw new IOException(
                    "Too many Content-Encoding layers: "
                            + encodings.length
                            + " (maximum "
                            + MAX_CONTENT_ENCODINGS
                            + ")");
        }

        for (String value : encodings) {
            String token = value.trim().toLowerCase(Locale.ROOT);

            if (!token.equals("gzip")
                    && !token.equals("x-gzip")
                    && !token.equals("deflate")
                    && !token.equals("identity")) {
                throw new IOException("Unsupported Content-Encoding: " + token);
            }
        }

        InputStream is = new ByteArrayInputStream(bytes);

        for (int i = encodings.length - 1; i >= 0; i--) {
            String token = encodings[i].trim().toLowerCase(Locale.ROOT);

            switch (token) {
                case "gzip", "x-gzip" -> is = new GZIPInputStream(is);
                case "deflate" -> is = new InflaterInputStream(is);
                case "identity" -> {}
                default -> throw new IOException("Unsupported Content-Encoding: " + token);
            }
        }

        try (InputStream in = is;
                ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int read;
            long total = 0;

            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > maxUncompressedBytes) {
                    throw new IOException(
                            "Decompressed response size exceeded maximum limit of "
                                    + maxUncompressedBytes
                                    + " bytes");
                }
                baos.write(buf, 0, read);
            }

            return baos.toString(StandardCharsets.UTF_8);
        }
    }
}
