// SPDX-License-Identifier: MIT
#include "decode.h"
#include <libavformat/avformat.h>
#include <libavcodec/avcodec.h>
#include <libavutil/opt.h>
#include <libswresample/swresample.h>

struct Audio {
    ReadAt read_at;
    void *source;
    int64_t size, offset;
    int io_error, pcm16, read_tags;
    AVIOContext *io;
    AVFormatContext *format;
    AVCodecContext *codec;
    AVStream *stream;
    AVPacket *packet;
    AVFrame *frame;
    SwrContext *swr;
    int rate, channels, stride, input_rate, input_format, input_channels;
    int draining, pending, used, packet_bytes;
    uint8_t *buffer;
    unsigned capacity;
    int64_t position, frames, data_start;
    uint8_t header[32];
};

static int read_packet(void *opaque, uint8_t *buf, int size) {
    Audio *a = opaque;
    if (a->io_error) return AVERROR(EIO);
    if (a->size >= 0 && a->offset >= a->size) return AVERROR_EOF;
    int n = a->read_at(a->source, a->offset, buf, size);
    if (n < 0 || (!n && a->size >= 0 && a->offset < a->size)) {
        a->io_error = 1;
        return AVERROR(EIO);
    }
    if (a->offset < sizeof(a->header) && n > 0)
        memcpy(a->header + a->offset, buf, FFMIN(n, sizeof(a->header) - a->offset));
    // APE has an index up front. Only seek to optional tail metadata on request.
    if (!a->read_tags && a->offset == 0 && n >= 4 && !memcmp(buf, "MAC ", 4))
        a->io->seekable = 0;
    a->offset += n;
    return n ? n : AVERROR_EOF;
}

static int64_t seek_bytes(void *opaque, int64_t off, int origin) {
    Audio *a = opaque;
    if (origin == AVSEEK_SIZE) return a->size;
    if (origin != SEEK_SET || off < 0 || (a->size >= 0 && off > a->size)) return AVERROR(EINVAL);
    return a->offset = off;
}

static void clear(Audio *a) {
    swr_free(&a->swr);
    avcodec_free_context(&a->codec);
    avformat_close_input(&a->format);
    if (a->io) av_freep(&a->io->buffer);
    avio_context_free(&a->io);
    av_frame_free(&a->frame);
    av_packet_free(&a->packet);
    av_freep(&a->buffer);
}

void tf_close(Audio *a) {
    if (a) clear(a);
    av_free(a);
}

static int next_frame(Audio *a) {
    for (;;) {
        int e = avcodec_receive_frame(a->codec, a->frame);
        if (e == AVERROR_EOF) return 0;
        if (e == 0) return (a->frame->flags & AV_FRAME_FLAG_CORRUPT) ? -1 : 1;
        if (e != AVERROR(EAGAIN) || a->draining) return -1;
        e = av_read_frame(a->format, a->packet);
        if (a->io_error) return TF_IO;
        if (e == AVERROR_EOF) {
            a->draining = 1;
            if (avcodec_send_packet(a->codec, NULL) < 0) return -1;
        } else {
            if (e < 0) return -1;
            if (a->packet->stream_index == a->stream->index) {
                if (!a->swr) {
                    a->data_start = a->packet->pos;
                    a->packet_bytes = a->packet->size;
                }
                e = (a->packet->flags & AV_PKT_FLAG_CORRUPT) ? -1 :
                    avcodec_send_packet(a->codec, a->packet);
            }
            av_packet_unref(a->packet);
            if (e < 0) return -1;
        }
    }
}

static int configure(Audio *a) {
    AVFrame *f = a->frame;
    if (f->sample_rate < 8000 || f->sample_rate > 2822400 ||
        f->ch_layout.nb_channels < 1 || f->ch_layout.nb_channels > 8) return -1;
    a->input_rate = a->rate = f->sample_rate;
    a->input_format = f->format;
    a->input_channels = f->ch_layout.nb_channels;
    a->channels = FFMIN(a->input_channels, 2);
    // DSD decoders yield one PCM sample per byte. Filter and decimate before the mixer.
    while (a->rate > 192000 || (a->pcm16 && a->rate > 96000)) a->rate /= 2;
    a->stride = a->channels * (a->pcm16 ? 2 : 4);
    AVChannelLayout layout;
    av_channel_layout_default(&layout, a->channels);
    int rc = swr_alloc_set_opts2(&a->swr, &layout, a->pcm16 ? AV_SAMPLE_FMT_S16 : AV_SAMPLE_FMT_FLT,
        a->rate, &f->ch_layout, f->format, f->sample_rate, 0, NULL);
    av_channel_layout_uninit(&layout);
    if (rc < 0 || swr_init(a->swr) < 0) return -1;
    return 0;
}

// Keep a partial decoded block across calls. Empty resampler output is not EOF.
static int fill(Audio *a) {
    for (;;) {
        int r = next_frame(a);
        if (r < 0) return r;
        AVFrame *f = a->frame;
        if (!a->swr && (!r || configure(a) < 0)) return -1;
        if (r && (f->sample_rate != a->input_rate || f->format != a->input_format ||
                  f->ch_layout.nb_channels != a->input_channels)) return -1;
        int n = swr_get_out_samples(a->swr, r ? f->nb_samples : 0);
        if (n < 0 || n > 4194304) return -1;
        if (!n && !r) return 0;
        av_fast_malloc(&a->buffer, &a->capacity, (size_t)FFMAX(n, 1) * a->stride);
        if (!a->buffer) return -1;
        a->used = 0;
        a->pending = swr_convert(a->swr, &a->buffer, FFMAX(n, 1),
            r ? (const uint8_t **)f->extended_data : NULL, r ? f->nb_samples : 0);
        if (!r || a->pending) return a->pending;
    }
}

static int start(Audio *a) {
    uint8_t *buf = av_malloc(32768);
    if (!buf) return -1;
    a->io = avio_alloc_context(buf, 32768, 0, a, read_packet, NULL, seek_bytes);
    if (!a->io) { av_free(buf); return -1; }
    a->format = avformat_alloc_context();
    a->packet = av_packet_alloc();
    a->frame = av_frame_alloc();
    if (!a->format || !a->packet || !a->frame) return -1;
    a->format->pb = a->io;
    a->format->flags |= AVFMT_FLAG_CUSTOM_IO;
    a->format->probesize = 128 * 1024;
    a->format->format_probesize = 64 * 1024;
    a->format->max_analyze_duration = 300000;
    if (avformat_open_input(&a->format, NULL, NULL, NULL) < 0) return -1;
    a->io->seekable = AVIO_SEEKABLE_NORMAL;
    // APE already has the complete seek table and sample count in its header.
    if (strcmp(a->format->iformat->name, "ape") && avformat_find_stream_info(a->format, NULL) < 0) return -1;
    int index = av_find_best_stream(a->format, AVMEDIA_TYPE_AUDIO, -1, -1, NULL, 0);
    if (index < 0) return -1;
    a->stream = a->format->streams[index];
    AVCodecParameters *par = a->stream->codecpar;
    const AVCodec *decoder = avcodec_find_decoder(par->codec_id);
    if (!decoder || !(a->codec = avcodec_alloc_context3(decoder))) return -1;
    if (avcodec_parameters_to_context(a->codec, par) < 0) return -1;
    a->codec->pkt_timebase = a->stream->time_base;
    a->codec->thread_count = 1;
    a->codec->err_recognition |= AV_EF_CRCCHECK | AV_EF_EXPLODE;
    if (avcodec_open2(a->codec, decoder, NULL) < 0 || fill(a) <= 0 || a->io_error) return -1;
    if (a->stream->duration > 0)
        a->frames = av_rescale_q(a->stream->duration, a->stream->time_base, (AVRational){1, a->rate});
    else if (a->format->duration > 0)
        a->frames = av_rescale(a->format->duration, a->rate, AV_TIME_BASE);
    // Raw DTS estimates duration from a nominal bitrate, which ignores
    // the two unused bits per word on DTS-CD. Estimate in physical packets
    // instead. This is a seek hint only, never an end-of-stream cutoff.
    if (par->codec_id == AV_CODEC_ID_DTS && a->packet_bytes > 0 && a->size > 0)
        a->frames = av_rescale(a->size / a->packet_bytes, a->frame->nb_samples, 1);
    // The SV8 demuxer reports only whole packets (up to 73728 samples each).
    // SH stores the original sample count as a big-endian base-128 integer.
    if (par->codec_id == AV_CODEC_ID_MUSEPACK8 && !memcmp(a->header, "MPCKSH", 6) &&
        !(a->header[6] & 128) && a->header[11] == 8) {
        int64_t total = 0;
        for (int i = 12; i < 20; ++i) {
            total = total * 128 + (a->header[i] & 127);
            if (!(a->header[i] & 128)) { a->frames = total; break; }
        }
    }
    if (par->codec_id == AV_CODEC_ID_OPUS && a->frames > par->initial_padding)
        a->frames -= par->initial_padding;
    if (a->frames < 0 || a->frames > (int64_t)a->rate * 86400 * 30) a->frames = 0;
    return 0;
}

Audio *tf_open(ReadAt read_at, void *source, int64_t length, int flags, int64_t info[4]) {
    Audio *a = av_mallocz(sizeof(*a));
    if (!a) return NULL;
    *a = (Audio){ .read_at = read_at, .source = source, .size = length,
                  .pcm16 = flags & TF_PCM16, .read_tags = flags & TF_READ_TAGS };
    if (start(a) < 0) {
        info[0] = a->io_error ? TF_IO : TF_BAD_AUDIO;
        tf_close(a);
        return NULL;
    }
    info[0] = a->rate;
    info[1] = a->channels;
    info[2] = a->frames;
    info[3] = a->codec->bits_per_raw_sample ?: a->codec->bits_per_coded_sample;
    return a;
}

const char *tf_tag(Audio *a, const char *name) {
    if (!a || !a->codec || !name) return NULL;
    const AVDictionaryEntry *entry = av_dict_get(a->stream->metadata, name, NULL, 0);
    if (!entry) entry = av_dict_get(a->format->metadata, name, NULL, 0);
    return entry ? entry->value : NULL;
}

int tf_read(Audio *a, void *out, int frames) {
    int done = 0;
    if (!a || !a->codec) return -1;
    if (a->codec->codec_id == AV_CODEC_ID_MUSEPACK8 && a->frames)
        frames = FFMIN(frames, FFMAX(0, a->frames - a->position));
    while (done < frames) {
        if (a->used == a->pending) {
            int r = fill(a);
            if (r < 0) return r;
            if (!r) break;
        }
        int n = FFMIN(frames - done, a->pending - a->used);
        if (out) memcpy((uint8_t *)out + done * a->stride, a->buffer + a->used * a->stride, n * a->stride);
        a->used += n;
        done += n;
        a->position += n;
    }
    return done;
}

int tf_seek(Audio *a, int64_t frame) {
    if (!a || frame < 0 || !a->codec) return -1;
    if (frame == a->position && !a->io_error) return 0;
    // A pending HTTP read can be interrupted by a newer seek.
    if (a->io_error) {
        a->position = -1;
        a->io_error = 0;
        a->io->error = a->io->eof_reached = 0;
    }
    enum AVCodecID id = a->codec->codec_id;
    // APE/TTA have frame indexes. Read just the containing packet and discard its prefix.
    // For other muxers avoid guessing timestamps where the codec has no accurate seek.
    int dsd = id == AV_CODEC_ID_DSD_LSBF_PLANAR || id == AV_CODEC_ID_DSD_MSBF_PLANAR ||
              id == AV_CODEC_ID_DSD_MSBF;
    if (frame == 0 || (dsd && frame < a->rate / 10) ||
        (id == AV_CODEC_ID_OPUS && frame < a->rate / 4))
        a->position = -1;
    else if (dsd && a->data_start > 0) {
        // DSF stores one block per channel, DFF interleaves bytes. Include filter preroll.
        int block = id == AV_CODEC_ID_DSD_MSBF ? 4096 :
            a->stream->codecpar->block_align / a->input_channels;
        if (block <= 0) return -1;
        int64_t sample = av_rescale(frame, a->input_rate, a->rate);
        sample = FFMAX(0, sample / block - 2) * block;
        int64_t off = a->data_start + sample * a->input_channels;
        if (avio_seek(a->io, off, SEEK_SET) != off) return a->io_error ? TF_IO : TF_BAD_AUDIO;
        avformat_flush(a->format);
        avcodec_flush_buffers(a->codec);
        swr_close(a->swr);
        if (swr_init(a->swr) < 0) return -1;
        a->draining = a->pending = a->used = 0;
        a->position = av_rescale(sample, a->rate, a->input_rate);
    } else if (id == AV_CODEC_ID_APE || id == AV_CODEC_ID_TTA || id == AV_CODEC_ID_WAVPACK ||
        id == AV_CODEC_ID_PCM_S16BE || id == AV_CODEC_ID_PCM_S24BE || id == AV_CODEC_ID_OPUS) {
        AVStream *s = a->stream;
        // Opus needs packets from before the requested time for its predictor to converge.
        int64_t from = id == AV_CODEC_ID_OPUS ? FFMAX(0, frame - a->rate / 4) : frame;
        int64_t ts = av_rescale_q(from, (AVRational){1, a->rate}, s->time_base);
        if (av_seek_frame(a->format, s->index, ts, AVSEEK_FLAG_BACKWARD) >= 0) {
            a->draining = a->pending = a->used = 0;
            avcodec_flush_buffers(a->codec);
            swr_close(a->swr);
            if (swr_init(a->swr) < 0) return -1;
            if (fill(a) > 0 && a->frame->pts != AV_NOPTS_VALUE) {
                int64_t pos = av_rescale_q(a->frame->pts, s->time_base, (AVRational){1, a->rate});
                if (pos >= 0 && pos <= frame) a->position = pos;
                else a->position = -1;
            } else a->position = -1;
        } else a->position = -1;
    }
    if (a->io_error) return TF_IO;
    // Never turn a broken APE index into a sequential download of the whole track.
    if (id == AV_CODEC_ID_APE && frame && a->position < 0) return TF_BAD_AUDIO;
    if (a->position < 0 || frame < a->position) {
        int rate = a->rate, channels = a->channels;
        clear(a);
        *a = (Audio){ .read_at = a->read_at, .source = a->source, .size = a->size, .pcm16 = a->pcm16 };
        if (start(a) < 0 || rate != a->rate || channels != a->channels) {
            // The consumer still owns buffers sized for the original stream.
            int failure = a->io_error ? TF_IO : TF_BAD_AUDIO;
            clear(a);
            return failure;
        }
    }
    while (frame > a->position) {
        int n = tf_read(a, NULL, FFMIN(frame - a->position, 8192));
        if (n <= 0) return n < 0 ? n : -1;
    }
    return 0;
}
