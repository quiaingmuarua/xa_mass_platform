package com.xa.mass.client;

import java.io.IOException;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;

/** Withholds a mutation body if a transport retry subscribes again. */
final class SingleSendBody implements BodyPublisher {
    private final BodyPublisher body;
    private final AtomicBoolean subscribed = new AtomicBoolean();

    SingleSendBody(String utf8Text) {
        this.body = BodyPublishers.ofString(Objects.requireNonNull(utf8Text, "Expected a mutation body"));
    }

    @Override public long contentLength() {
        // A known length of zero lets HttpClient skip subscription entirely.
        return body.contentLength() == 0 ? -1 : body.contentLength();
    }

    @Override public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
        Objects.requireNonNull(subscriber);
        if (subscribed.compareAndSet(false, true)) {
            body.subscribe(subscriber);
            return;
        }
        subscriber.onSubscribe(new Flow.Subscription() {
            @Override public void request(long count) {}
            @Override public void cancel() {}
        });
        subscriber.onError(new IOException("Mutation body was already sent"));
    }
}
