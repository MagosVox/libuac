// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
// This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy of the MPL was not distributed with this file, You can obtain one at https://mozilla.org/MPL/2.0/.

/*
 * uac_stream.h -- isochronous OUT transport for one USB Audio Class playback stream, over Linux usbdevfs.
 *
 * What it does: selects the alternate setting, then runs a worker thread that pulls whole audio frames from a
 * caller-supplied source, packs them into isochronous packets sized to the nominal rate (or, for an asynchronous
 * endpoint with an explicit feedback endpoint, to the rate the device reports), submits them, reaps them and
 * counts what happened. It does no control transfers: clock selection, sample-rate setting, volume and the
 * interface claim belong to the caller.
 *
 * Order of calls (the USB Audio specifications state none)
 *   UAC2: claim the AudioStreaming interface, wait 60 ms, set the clock and check readyToOpen (the Clock Valid
 *   poll is informational), uac_stream_open, start.
 *   UAC1: claim the AudioStreaming interface, wait 60 ms, uac_stream_open, set the endpoint sampling frequency, start.
 * The configuration is fixed for the life of a stream. A rate or format change is stop, close, free, configure,
 * open.
 * A stream streams once: start runs once per open.
 *
 * Lifecycle
 *   open -> start -> (pause -> resume)* -> stop -> close -> free.
 *   - open duplicates the descriptor, selects the alternate and allocates; it sends no isochronous traffic.
 *     It always selects alternate 0 first, settles 50 ms, selects the alternate with up to 5 attempts and
 *     backoff, then waits 150 ms. EPROTO, EINTR, EPIPE, EIO, EBUSY, ENOSPC and ENOMEM retry with waits of
 *     5, 10, 20 and 40 ms (EINTR waits none); ETIMEDOUT retries once per open; every other errno stops at
 *     once.
 *   - start submits the feedback URBs and starts the worker. The worker is held back until the source holds
 *     50 ms of audio at the nominal rate (polled every 1 ms; stop ends the wait), so a source that never holds
 *     that much never begins. Once the worker runs, a source with fewer frames than one gets idle fill.
 *     start is valid once per open: after stop it returns UAC_ERR_STATE.
 *   - pause ends the pulling of audio and keeps the bus clocked with idle fill; resume goes back to the source.
 *     pause waits for the queued URBs to play out, as stop does, and returns UAC_ERR_DRAIN if the kernel did not
 *     return them; their slots are retained and close releases them, and the pause stays in force. Neither call
 *     starts or stops the worker; resume only clears the pause.
 *   - stop is the natural ending of content: it asks the worker for an idle tail and waits until 10 ms of idle
 *     fill has been reaped, at most 50 ms (counted in 1 ms parks, not measured), so a DoP receiver keeps lock
 *     through the end of the audio. Audio the source still holds keeps flowing during the wait, which is at most
 *     50 ms; whatever audio is left beyond it is cut when the worker is joined. For a natural end, let the source
 *     run empty first. A worker still held at the startup gate sends nothing, so the wait runs to its cap. This
 *     natural path does not realign the DoP idle pattern. A stop on request is uac_stream_flush then
 *     uac_stream_stop: the queue is drained, the DoP idle pattern is realigned and the tail is counted as
 *     seek_silence_frames. close never sends a tail: it is an abort.
 *   - stop ends the worker and then plays out the queued URBs: it waits for each to complete, and only URBs
 *     the device does not return are cancelled. The alternate stays selected. It is the end of streaming, from
 *     any state: start after it returns UAC_ERR_STATE. It returns UAC_ERR_DRAIN if the kernel did not return
 *     every URB; their slots are retained and close releases them. A second stop after UAC_ERR_DRAIN returns
 *     UAC_OK. The feedback URBs stay in flight after stop until close.
 *   - A device that is gone fails every submit; the worker keeps running, counts the failures and keeps pulling
 *     audio until stop or close.
 *   - close is an abort: it selects alternate 0, cancels, reaps and releases. Idempotent. The handle stays
 *     valid, for uac_stream_get_counters, until uac_stream_free.
 *   - To end content cleanly: the source runs empty, stop plays out the queue and then the tail, close, free.
 *   - Stop ends idle fill after its 10 ms tail, so a DoP receiver drops lock then. A caller that wants lock held
 *     across a gap stays started with an empty source, or pauses.
 *
 * Ownership rules
 *   - One stream per device file descriptor (not enforced), and no other reaper on that descriptor's open file description
 *     (an Android UsbRequest on the same connection is one). usbfs keeps one completion queue per open file
 *     description; a second reaper would take this stream's completions.
 *   - open duplicates the descriptor and owns only the duplicate, closed on every failure path and at close.
 *     The caller keeps the original and the interface claim.
 *
 * Threads and callbacks
 *   available and pull run on the worker thread (a plain native thread, not attached to any runtime), pull
 *   with the stream lock held. The log hook runs on any thread that calls the stream API and on the worker, with
 *   the stream lock held (open excepted: the stream is not yet shared). No callback may block or call any
 *   uac_stream_* function; a call made from the worker thread returns UAC_ERR_STATE (or does nothing, for close
 *   and free). The caller must hold no lock that available, pull or the log hook takes while it calls pause,
 *   flush, stop, close or uac_stream_get_counters. available may shrink only through pull and through the flush callback
 *   of uac_stream_flush.
 *   open, start, pause, resume, flush, set_dop_marker, stop, close and free must come from one control thread
 *   at a time. get_counters may be called from any other thread; it takes the stream lock, so it can wait for pause, flush, stop or close
 *   to finish.
 *   The worker asks the system for nice -19 once, and ignores the answer. An unprivileged process may be refused,
 *   so a caller that needs the raised priority applies it itself, with uac_stream_worker_tid, after start.
 *
 * Source contract
 *   available(user) returns the number of whole frames ready now. pull(user, dst, frames) copies exactly that
 *   many whole frames, never more than available last reported. Frame layout is the wire layout
 *   (frame_bytes bytes per frame), except in the DoP domains, where one frame is 2 DSD bytes per channel
 *   (every channel's earlier byte first, then every channel's later byte) and the stream packs it.
 *
 * Queue depth
 *   max_inflight_ms is the most audio held in the kernel queue. It must exceed the audio in one URB (8 packets)
 *   or the bus runs dry between submissions. The value is clamped to 1..100; there is no default at this level.
 */
#ifndef LIBUAC_UAC_STREAM_H
#define LIBUAC_UAC_STREAM_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct uac_stream uac_stream;

typedef enum uac_status {
    UAC_OK = 0,
    UAC_ERR_CONFIG = 1,         /* the configuration is inconsistent or out of range; nothing was touched */
    UAC_ERR_STATE = 2,          /* the call is not valid in the stream's current state, or came from the worker */
    UAC_ERR_DUP = 3,            /* the descriptor could not be duplicated */
    UAC_ERR_SET_INTERFACE = 4,  /* the alternate setting was refused; see uac_last_open_errno */
    UAC_ERR_ALLOC = 5,          /* the URB slots could not be allocated */
    UAC_ERR_THREAD = 6,         /* the worker thread could not be created */
    UAC_ERR_DRAIN = 7           /* uac_stream_stop, uac_stream_pause or uac_stream_flush: in-flight URBs did not
                                   drain; their slots are retained and close releases them */
} uac_status;

/* Endpoint synchronization type: bits 3..2 of the data endpoint's bmAttributes. */
typedef enum uac_sync {
    UAC_SYNC_NONE = 0,
    UAC_SYNC_ASYNC = 1,
    UAC_SYNC_ADAPTIVE = 2,
    UAC_SYNC_SYNCHRONOUS = 3
} uac_sync;

/*
 * What the frames are, and so what idle fill the stream sends when the source has none. Always set by the caller.
 *   PCM        frames are wire-ready PCM; idle fill is zero bytes.
 *   DSD_MSB    frames are wire-ready native DSD, MSB first; idle fill is 0x69 repeated.
 *   DSD_LSB    frames are wire-ready native DSD, LSB first; idle fill is 0x96 repeated.
 *   DOP_MSB    the source supplies raw DSD, MSB-first bytes; the stream packs DSD over PCM (S24_3LE only).
 *   DOP_LSB    the source supplies raw DSD, LSB-first bytes; the stream reverses each byte while packing.
 * In both DoP domains the stream owns the marker phase of audio frames. Idle fill is a two-frame pattern (marker
 * 0x05 then 0xFA, payload 0x69 for DOP_MSB and 0x96 for DOP_LSB) that advances by every idle byte sent and is
 * realigned to the audio's next marker only by uac_stream_pause and uac_stream_flush (the marker is read from the
 * wire phase, which is fixed when audio is packed at pull).
 */
typedef enum uac_domain {
    UAC_DOMAIN_PCM = 0,
    UAC_DOMAIN_DSD_MSB = 1,
    UAC_DOMAIN_DSD_LSB = 2,
    UAC_DOMAIN_DOP_MSB = 3,
    UAC_DOMAIN_DOP_LSB = 4
} uac_domain;

typedef void (*uac_log_fn)(void* user, int level, const char* message);  /* level: 0 info, 1 warning, 2 error */
typedef int (*uac_available_fn)(void* user);                              /* whole frames ready now, >= 0 */
typedef void (*uac_pull_fn)(void* user, uint8_t* dst, int frames);
typedef void (*uac_flush_fn)(void* user);                                 /* empties the source; see uac_stream_flush */

typedef struct uac_stream_config {
    uint32_t struct_size;         /* sizeof(uac_stream_config); open refuses any other value */

    /* Bus geometry, derived by the caller from the descriptors and the negotiated speed. */
    int packet_rate_hz;           /* packets per second: high speed 8000/2^(bInterval-1), full speed 1000/bInterval;
                                     values below 1 are read as 1 */
    int bytes_per_interval;       /* decoded wMaxPacketSize: the most bytes one packet may carry; >= frame_bytes */

    /* Interface and data endpoint. */
    int interface_number;
    int alt_setting;              /* the alternate to select; alternate 0 is the idle setting and normally has no
                                     endpoint, but it is not refused */
    int endpoint_address;         /* the OUT data endpoint, bit 7 clear */
    int sync;                     /* uac_sync; only the low two bits are read */

    /* Explicit feedback endpoint. Feedback runs only with UAC_SYNC_ASYNC and a feedback_endpoint_address above 0;
       otherwise it is off and the stream is paced by the nominal rate. */
    int feedback_endpoint_address;/* IN endpoint address, bit 7 set */
    int feedback_max_packet_bytes;/* the feedback endpoint's decoded wMaxPacketSize, 0 if unknown. Bytes requested
                                     per packet: this when above 0, else feedback_size_hint, at most 4 */
    int feedback_size_hint;       /* 3 (10.14, full speed) or 4 (16.16, high speed); any value but 3 reads as 4 */
    int feedback_discovery_permitted; /* exactly 1 lets the stream search for an octave shift in the feedback value;
                                     any other value reads every sample as it arrived */

    /* Format. frame_bytes == subslot_bytes * channels. */
    int sample_rate_hz;           /* frames per second on the wire */
    int channels;                 /* used by the DoP domains; frame_bytes must be 3 * channels there. This level does
                                     not check the channel count; the Android adapter refuses any count but 2 */
    int subslot_bytes;            /* informational: bytes per sample on the wire */
    int frame_bytes;              /* bytes per frame on the wire, >= 1 */
    int domain;                   /* uac_domain */

    int max_inflight_ms;          /* the most audio held in the kernel queue; clamped to 1..100 */

    /* Source and logging. */
    uac_available_fn available;
    uac_pull_fn pull;
    void* source_user;
    uac_log_fn log;               /* NULL: silent */
    void* log_user;
} uac_stream_config;

/* The counters. Every field is a running total since open unless noted. */
struct uac_stream_counters {
    uint32_t struct_size;               /* sizeof(struct uac_stream_counters), set by the caller */
    int64_t last_packet_bytes;          /* length of the most recently sized packet */
    int64_t bytes_written;              /* bytes in audio URBs built, accepted or not; idle URBs count when accepted */
    int64_t frames_written;             /* frames in those bytes */
    int64_t write_count;                /* URBs counted as bytes_written */
    int64_t feedback_submitted;         /* feedback URBs accepted by the kernel */
    int64_t feedback_reaped;            /* feedback URBs completed */
    int64_t feedback_anomalies;         /* bad feedback packets and completions this stream does not own */
    int64_t feedback_active;            /* 1 while feedback slots are held */
    int64_t feedback_last_errno;        /* errno of the last refused feedback submit */
    int64_t feedback_rate_q16;          /* smoothed device rate in Hz * 65536 */
    int64_t feedback_empty_reaps;       /* feedback completions that carried no data */
    int64_t underrun_events;            /* idle URBs sent because the source had less than one frame, not paused */
    int64_t underrun_silence_frames;    /* frames of idle fill sent for those */
    int64_t pause_silence_frames;       /* frames of idle fill sent while paused */
    int64_t seek_silence_frames;        /* frames of idle fill sent after a flush, until the source refilled */
    int64_t graceful_drain_silence_frames; /* frames of idle fill sent as the tail before stop ends the worker */
    int64_t max_reap_ns;                /* longest reap-and-feedback step of one worker iteration */
    int64_t max_submit_ns;              /* longest URB submit */
    int64_t total_reap_ns;              /* total time in the reap-and-feedback step */
    int64_t backpressure_events;        /* worker iterations held back by a full queue */
    int64_t feedback_trusted;           /* 1 once feedback paces the stream (held until close) */
    int64_t feedback_convergence;       /* in-band feedback samples counted toward trust */
    int64_t feedback_deviation_ppm;     /* smoothed device rate vs nominal, 0 until trusted */
    int64_t drain_timeouts;             /* drains that left URBs un-reaped */
    int64_t iso_frame_errors;           /* URBs reaped with a failed packet (other than a cancelled one) */
    int64_t feedback_width_arrived;     /* byte length of the last non-empty feedback packet */
    int64_t feedback_shift;             /* octave shift applied to feedback, -5..5 */
    int64_t feedback_discovery;         /* 0 inactive, 1 searching, 2 locked */
    int64_t packet_clamps;              /* packets cut to bytes_per_interval; above 0 means the plan is wrong */
    int64_t submit_failures;            /* refused data or idle submits */
    int64_t device_lost;                /* 1 once a submit failed with ENODEV, ESHUTDOWN or ENOENT; the worker goes on */
    int64_t last_submit_errno;          /* errno of the last refused submit */
};

/*
 * Validates the configuration, duplicates usbfs_fd, selects the alternate setting and allocates the URB and
 * feedback slots. On UAC_OK *out is the new stream. On failure *out is NULL.
 */
uac_status uac_stream_open(const uac_stream_config* config, int usbfs_fd, uac_stream** out);

/* The diagnostics of the last uac_stream_open that returned UAC_ERR_SET_INTERFACE on this thread: the errno of
   the refusal, the number of select attempts made (1..5), and 1 when any request of that open, the alternate-0
   request included, timed out (else 0). A caller applies its own retry policy from these. */
int uac_last_open_errno(void);
int uac_last_open_attempts(void);
int uac_last_open_timeout_seen(void);

uac_status uac_stream_start(uac_stream* stream);

/* While paused the worker sends idle fill and pulls nothing. UAC_ERR_STATE after close; UAC_ERR_DRAIN as above. */
uac_status uac_stream_pause(uac_stream* stream);
uac_status uac_stream_resume(uac_stream* stream);

/*
 * Repositions the source. Under the stream lock it calls flush (when not NULL), which must empty the source; it
 * then reseeds the packet accumulator, waits for the queued URBs to play out as stop does, and realigns the DoP
 * idle pattern with the marker of the last audio frame. From the call until the source holds more than 50 ms of
 * audio again, the worker sends idle fill (counted as seek_silence_frames) and pulls nothing; the caller keeps
 * available() at 0 until the source is repositioned. UAC_ERR_STATE after close; UAC_ERR_DRAIN as above.
 */
uac_status uac_stream_flush(uac_stream* stream, uac_flush_fn flush, void* user);

/* Sets the marker phase of the next audio frame in a DoP domain (even != 0: the 0x05 marker). Call it after a
   flush, once the source holds the new position. UAC_ERR_STATE after close. */
uac_status uac_stream_set_dop_marker(uac_stream* stream, int even);
uac_status uac_stream_stop(uac_stream* stream);
void uac_stream_close(uac_stream* stream);

/* The worker's OS thread id (Linux TID) while started, else -1. */
int uac_stream_worker_tid(const uac_stream* stream);

/* Closes if still open, then releases the handle. NULL is accepted. */
void uac_stream_free(uac_stream* stream);

/* Copies the counters under the stream lock. out->struct_size must be sizeof(struct uac_stream_counters). */
uac_status uac_stream_get_counters(const uac_stream* stream, struct uac_stream_counters* out);

#ifdef __cplusplus
}
#endif
#endif
