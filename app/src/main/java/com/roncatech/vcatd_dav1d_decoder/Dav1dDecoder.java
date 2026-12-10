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

import android.view.Surface;

import com.roncatech.vcat.decoder_plugin_api.MultiOutputDecoder;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.decoder.DecoderOutputBuffer;
import androidx.media3.decoder.VideoDecoderOutputBuffer;
 class Dav1dDecoder
        extends MultiOutputDecoder<DecoderInputBuffer, Dav1dOutputBuffer, Dav1dDecoderException> {

    // Local copy of the 2.x buffer flag to avoid Media3 suggestions.
    // FLAG_DECODE_ONLY is no longer applied here, matching vcatd-dav2d-plugin: the renderer drops
    // late pictures by timestamp, and VCAT playback never seeks.
    private static final int FLAG_END_OF_STREAM = 0x4;

    private static final int NUM_INPUT_BUFFERS = 8;
    private static final int NUM_OUTPUT_BUFFERS = 4;

    private final int frameThreads;
    private final int tileThreads;

    private long nativeCtx; // 0 when released
    private Format inputFormat;

    private boolean eosSignaled = false;

    Dav1dDecoder(int frameThreads, int tileThreads) throws Dav1dDecoderException {
        super(
                new DecoderInputBuffer[NUM_INPUT_BUFFERS],
                new Dav1dOutputBuffer[NUM_OUTPUT_BUFFERS],
                "vcat-dav1d-dec");

        this.frameThreads = Math.max(1, frameThreads);
        this.tileThreads  = Math.max(1, tileThreads);

        nativeCtx = NativeDav1d.nativeCreate(this.frameThreads, this.tileThreads);
        if (nativeCtx == 0) {
            throw new Dav1dDecoderException("nativeCreate failed");
        }
    }

    // Dav1dDecoder.java (add this)
    void setOutputSurface(@androidx.annotation.Nullable Surface surface) {
        if (nativeCtx == 0) return;
        NativeDav1d.nativeSetSurface(nativeCtx, surface); // caches/replaces ANativeWindow in native
    }


    @Override
    public String getName() {
        return "vcat-dav1d-" + NativeDav1d.dav1dGetVersion();
    }

    /** Called by the renderer on input format changes. */
    void setInputFormat(Format format) {
        this.inputFormat = format;
    }

    @Override
    protected Dav1dOutputBuffer createOutputBuffer() {
        return new Dav1dOutputBuffer(
                new VideoDecoderOutputBuffer.Owner() {
                    @Override
                    public void releaseOutputBuffer(DecoderOutputBuffer buffer) {
                        Dav1dDecoder.this.releaseOutputBuffer((Dav1dOutputBuffer) buffer);
                    }
                });
    }

    @Override
    protected DecoderInputBuffer createInputBuffer() {
        return new DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT);
    }

    @Override
    protected Dav1dDecoderException createUnexpectedDecodeException(Throwable error) {
        return new Dav1dDecoderException("Unexpected decode error", error);
    }

    @Override
    protected void releaseOutputBuffer(Dav1dOutputBuffer out) {
        if (out.nativePic != 0 && nativeCtx != 0) {
            NativeDav1d.nativeReleasePicture(nativeCtx, out.nativePic);
            out.nativePic = 0;
        }
        super.releaseOutputBuffer(out);
    }

    @Override
    public void release() {
        if (nativeCtx != 0) {
            NativeDav1d.nativeSetSurface(nativeCtx, null);
        }
        super.release();
        if (nativeCtx != 0) {
            NativeDav1d.nativeClose(nativeCtx);
            nativeCtx = 0;
        }
    }

    @Override
    protected Dav1dDecoderException sendInput(DecoderInputBuffer in, boolean reset) {
        if (nativeCtx == 0) return new Dav1dDecoderException("Decoder released");
        if (reset) { NativeDav1d.nativeFlush(nativeCtx); eosSignaled = false; }

        if (in.isEndOfStream()) {
            NativeDav1d.nativeSignalEof(nativeCtx);
            eosSignaled = true;
            return null;
        }
        if (in.data == null) return new Dav1dDecoderException("Input buffer has no data");

        // Always enqueue. The caller has already dequeued this buffer, so declining it would drop
        // the packet rather than defer it. The native side never refuses input.
        int rc = NativeDav1d.nativeQueueInput(
                nativeCtx, in.data, in.data.position(), in.data.remaining(), in.timeUs);
        if (rc != 0) return new Dav1dDecoderException("nativeQueueInput failed: " + rc);
        return null;
    }

    @Override
    protected boolean fillOutput(Dav1dOutputBuffer out) throws Dav1dDecoderException {
        if (nativeCtx == 0) return false;
        int[] wh = new int[2];
        long[] pts = new long[1];
        // Native side unchanged: it drains every picture dav1d has ready into its queue and hands
        // out one per call, so dav1d's decode pattern is the same as before this change.
        long h = NativeDav1d.nativeDequeueFrame(nativeCtx, wh, pts);
        if (wh[0] == -1) throw new Dav1dDecoderException("dav1d_get_picture failed: " + wh[1]);
        if (h != 0) {
            out.mode = C.VIDEO_OUTPUT_MODE_SURFACE_YUV;
            out.timeUs = pts[0];
            out.width = wh[0];
            out.height = wh[1];
            out.format = inputFormat;
            out.nativePic = h;
            return true;
        }
        // Nothing left. Only once the decoder is drained does end of stream actually hold;
        // reporting it while pictures are still parked would truncate the tail of the clip.
        if (eosSignaled) {
            out.addFlag(FLAG_END_OF_STREAM);
            out.timeUs = 0;
            return true;
        }
        return false;
    }

    /** Called by the renderer to blit the decoded frame to a Surface. */
    void renderToSurface(Dav1dOutputBuffer out) throws Dav1dDecoderException {
        if (nativeCtx == 0 || out.nativePic == 0) return;
        int rc = NativeDav1d.nativeRenderToSurface(nativeCtx, out.nativePic);
        if (rc < 0) {
            throw new Dav1dDecoderException("nativeRenderToSurface failed: " + rc);
        }
    }

}
