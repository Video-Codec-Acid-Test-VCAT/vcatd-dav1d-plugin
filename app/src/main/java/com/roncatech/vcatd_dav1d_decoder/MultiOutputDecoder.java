/*
 * vcat-d (Video Codec Acid Test)
 *
 * SPDX-FileCopyrightText: Copyright (C) 2020-2026 vcat-d authors and RoncaTech
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * This file is part of vcat-d.
 *
 * vcat-d is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * vcat-d is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with vcat-d. If not, see <https://www.gnu.org/licenses/gpl-3.0.html>.
 *
 * For proprietary/commercial use cases, a written GPL-3.0 waiver or
 * a separate commercial license is required from RoncaTech LLC.
 *
 * All vcat-d artwork is owned exclusively by RoncaTech LLC. Use of vcat-d logos
 * and artwork is permitted for the purpose of discussing, documenting,
 * or promoting vcat-d itself. Any other use requires prior written permission
 * from RoncaTech LLC.
 *
 * Contact: legal@roncatech.com
 */

package com.roncatech.vcatd_dav1d_decoder;

import com.google.android.exoplayer2.decoder.Decoder;
import com.google.android.exoplayer2.decoder.DecoderException;
import com.google.android.exoplayer2.decoder.DecoderInputBuffer;
import com.google.android.exoplayer2.decoder.DecoderOutputBuffer;

import java.util.ArrayDeque;

/**
 * A {@link Decoder} that can emit more than one output buffer per input buffer.
 *
 * <p>This exists because {@link com.google.android.exoplayer2.decoder.SimpleDecoder} cannot. Its
 * worker takes one input and one output buffer per iteration and calls {@code decode(in, out)},
 * so output is capped at the input rate, and its {@code dequeueOutputBuffer()} is final, so a
 * subclass cannot inject the surplus.
 *
 * <p>That cap is wrong for AV2 with alt-ref, where one temporal unit yields more than one
 * displayed picture: measured at 130 pictures from 70 packets (1.86x) on
 * rerun_OldTownCrossp50_960x540_qp180.ivf and 390 from 227 (1.72x) on
 * Ballet_1920x1080_30fps_altref1_qp160. Under a 1:1 cap only 54% and 58% of frames can ever
 * reach the screen; the rest pile up inside the decoder, which both drops roughly half the
 * frames and grows without bound across a looping playlist.
 *
 * <p>Ported from vcatd-dav2d-plugin for dav1d, where the cap shows up differently. AV1 yields one
 * shown picture per temporal unit, but with frame threading dav1d holds pictures back while its
 * pipeline fills (2 at threads=2). Under SimpleDecoder that cost exactly 2 frames per clip,
 * measured on SM-S938U1 (dav1d CLOSE stats decoded=3600 pics_out=3598): an output buffer is
 * queued for every input even when dav1d has no picture yet, so the first 2 inputs of each clip
 * produced empty buffers that the renderer counted as dropped frames; and SimpleDecoder never
 * calls decode() for the end-of-stream buffer, so the 2 pictures still inside dav1d at the end of
 * each clip were never drained. Here only real pictures are emitted, and end of stream is
 * reported only once the decoder has been drained.
 *
 * <p>The loop here prefers draining: whenever a free output buffer and a ready picture exist it
 * emits, and it only consumes an input buffer when the decoder has nothing left to give. The
 * division of labour with the subclass is therefore {@link #sendInput} (hand a packet to the
 * decoder, produce nothing) and {@link #fillOutput} (take the next ready picture, if any).
 */
abstract class MultiOutputDecoder<I extends DecoderInputBuffer,
                                  O extends DecoderOutputBuffer,
                                  E extends DecoderException>
        implements Decoder<I, O, E> {

    private final Thread thread;
    private final Object lock = new Object();

    private final ArrayDeque<I> queuedInputBuffers = new ArrayDeque<>();
    private final ArrayDeque<O> queuedOutputBuffers = new ArrayDeque<>();
    private final I[] availableInputBuffers;
    private final O[] availableOutputBuffers;
    private int availableInputBufferCount;
    private int availableOutputBufferCount;

    private I dequeuedInputBuffer;
    private E exception;
    private boolean flushed;
    private boolean released;

    /**
     * Whether the decoder might still hand back a picture without being given more input. Set
     * when a packet goes in or a picture comes out, cleared when a drain comes up empty, so the
     * worker can block instead of spinning on an empty decoder.
     */
    private boolean mayHaveOutput;

    protected MultiOutputDecoder(I[] inputBuffers, O[] outputBuffers) {
        availableInputBuffers = inputBuffers;
        availableInputBufferCount = inputBuffers.length;
        for (int i = 0; i < availableInputBufferCount; i++) {
            availableInputBuffers[i] = createInputBuffer();
        }
        availableOutputBuffers = outputBuffers;
        availableOutputBufferCount = outputBuffers.length;
        for (int i = 0; i < availableOutputBufferCount; i++) {
            availableOutputBuffers[i] = createOutputBuffer();
        }
        thread = new Thread("vcat-dav1d-dec") {
            @Override public void run() { MultiOutputDecoder.this.run(); }
        };
        thread.start();
    }

    // ---- Decoder ----

    @Override
    public final I dequeueInputBuffer() throws E {
        synchronized (lock) {
            maybeThrowException();
            if (dequeuedInputBuffer != null) {
                throw new IllegalStateException("Input buffer already dequeued");
            }
            dequeuedInputBuffer = availableInputBufferCount == 0
                    ? null : availableInputBuffers[--availableInputBufferCount];
            return dequeuedInputBuffer;
        }
    }

    @Override
    public final void queueInputBuffer(I inputBuffer) throws E {
        synchronized (lock) {
            maybeThrowException();
            if (inputBuffer != dequeuedInputBuffer) {
                throw new IllegalStateException("Unexpected input buffer");
            }
            queuedInputBuffers.addLast(inputBuffer);
            dequeuedInputBuffer = null;
            lock.notify();
        }
    }

    @Override
    public final O dequeueOutputBuffer() throws E {
        synchronized (lock) {
            maybeThrowException();
            return queuedOutputBuffers.isEmpty() ? null : queuedOutputBuffers.removeFirst();
        }
    }

    @Override
    public final void flush() {
        synchronized (lock) {
            flushed = true;
            mayHaveOutput = false;
            if (dequeuedInputBuffer != null) {
                recycleInput(dequeuedInputBuffer);
                dequeuedInputBuffer = null;
            }
            while (!queuedInputBuffers.isEmpty()) {
                recycleInput(queuedInputBuffers.removeFirst());
            }
            while (!queuedOutputBuffers.isEmpty()) {
                // release() routes back through releaseOutputBuffer(), which frees the picture.
                queuedOutputBuffers.removeFirst().release();
            }
        }
    }

    @Override
    public void release() {
        synchronized (lock) {
            released = true;
            lock.notify();
        }
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- For subclasses ----

    protected abstract I createInputBuffer();

    protected abstract O createOutputBuffer();

    protected abstract E createUnexpectedDecodeException(Throwable error);

    /**
     * Hands one input buffer to the decoder. Produces no output; {@link #fillOutput} does that.
     *
     * @param reset whether the decoder should be flushed before this buffer.
     * @return an exception to surface, or null on success.
     */
    protected abstract E sendInput(I inputBuffer, boolean reset);

    /**
     * Fills {@code outputBuffer} with the next picture the decoder has ready.
     *
     * @return true if a picture was written, false if the decoder has none right now.
     * @throws E if the decoder reported an error.
     */
    protected abstract boolean fillOutput(O outputBuffer) throws E;

    /** Returns a spent output buffer to the pool. Overridden to free the native picture. */
    protected void releaseOutputBuffer(O outputBuffer) {
        synchronized (lock) {
            outputBuffer.clear();
            availableOutputBuffers[availableOutputBufferCount++] = outputBuffer;
            lock.notify();
        }
    }

    // ---- Worker ----

    private void run() {
        try {
            while (iterate()) { /* until released */ }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean iterate() throws InterruptedException {
        I inputBuffer;
        O outputBuffer;
        boolean reset;

        synchronized (lock) {
            while (!released && !canWork()) {
                lock.wait();
            }
            if (released) return false;

            outputBuffer = availableOutputBuffers[--availableOutputBufferCount];
            // Drain before feeding. A picture already decoded is owed to the renderer, and taking
            // another input first would let the backlog grow past the output pool.
            if (mayHaveOutput) {
                inputBuffer = null;
                reset = false;
            } else {
                inputBuffer = queuedInputBuffers.removeFirst();
                reset = flushed;
                flushed = false;
            }
        }

        E error = null;
        boolean produced = false;
        try {
            if (inputBuffer != null) {
                error = sendInput(inputBuffer, reset);
                if (error == null) {
                    synchronized (lock) { mayHaveOutput = true; }
                }
            }
            if (error == null) {
                produced = fillOutput(outputBuffer);
            }
        } catch (DecoderException e) {
            @SuppressWarnings("unchecked") E typed = (E) e;
            error = typed;
        } catch (RuntimeException e) {
            error = createUnexpectedDecodeException(e);
        } catch (OutOfMemoryError e) {
            error = createUnexpectedDecodeException(e);
        }

        synchronized (lock) {
            if (inputBuffer != null) {
                recycleInput(inputBuffer);
            }
            if (error != null) {
                exception = error;
                outputBuffer.clear();
                availableOutputBuffers[availableOutputBufferCount++] = outputBuffer;
            } else if (produced) {
                mayHaveOutput = true;          // there may be another behind it
                queuedOutputBuffers.addLast(outputBuffer);
            } else {
                // Nothing ready: stop draining until more input arrives, or we would spin.
                mayHaveOutput = false;
                outputBuffer.clear();
                availableOutputBuffers[availableOutputBufferCount++] = outputBuffer;
            }
            lock.notify();
        }
        return true;
    }

    /** Work needs a free output buffer, plus either a ready picture or a packet to feed. */
    private boolean canWork() {
        return availableOutputBufferCount > 0
                && (mayHaveOutput || !queuedInputBuffers.isEmpty());
    }

    private void recycleInput(I inputBuffer) {
        inputBuffer.clear();
        availableInputBuffers[availableInputBufferCount++] = inputBuffer;
    }

    private void maybeThrowException() throws E {
        if (exception != null) {
            E e = exception;
            exception = null;   // surfaced once; the renderer tears the decoder down
            throw e;
        }
    }
}
