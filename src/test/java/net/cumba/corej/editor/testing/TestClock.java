package net.cumba.corej.editor.testing;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.concurrent.atomic.AtomicReference;

/** A clock a test moves by hand: time passes only when the test says so. */
public final class TestClock implements InstantSource
{

    private final AtomicReference<Instant> now;

    /** A clock standing at a fixed, arbitrary instant. */
    public TestClock()
    {
        now = new AtomicReference<>(Instant.parse("2026-11-19T10:00:00Z"));
    }


    @Override
    public Instant instant()
    {
        return now.get();
    }


    /** Moves the clock forward. */
    public void advance(Duration aBy)
    {
        now.updateAndGet(t -> t.plus(aBy));
    }
}
