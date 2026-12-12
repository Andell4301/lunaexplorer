#include <errno.h>
#include <limits.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>

#include <jni.h>
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/audio_fifo.h>
#include <libavutil/channel_layout.h>
#include <libavutil/log.h>
#include <libavutil/mem.h>
#include <libavutil/opt.h>
#include <libavutil/samplefmt.h>
#include <libswresample/swresample.h>

#define IO_CAPACITY (64 * 1024)
#define MAX_SAMPLES (1 << 18)

enum OutputType { OUTPUT_MP3, OUTPUT_FLAC, OUTPUT_WAV, OUTPUT_M4A };
enum Result { OK, INPUT_ERROR, NO_AUDIO, OUTPUT_ERROR, UNSUPPORTED_AUDIO };

typedef struct {
    JNIEnv *env;
    jobject callbacks;
    jbyteArray bytes;
    jmethodID read;
    jmethodID write;
    jmethodID seek_input;
    jmethodID seek_output;
    jmethodID active;
} Bridge;

static int read_input(void *opaque, uint8_t *buffer, int size)
{
    Bridge *bridge = opaque;
    JNIEnv *env = bridge->env;
    if ((*env)->ExceptionCheck(env))
        return AVERROR_EXIT;
    const int length = size < IO_CAPACITY ? size : IO_CAPACITY;
    int count = (*env)->CallIntMethod(env, bridge->callbacks, bridge->read, bridge->bytes, length);
    if ((*env)->ExceptionCheck(env))
        return AVERROR_EXIT;
    if (count < 0)
        return AVERROR_EOF;
    if (count == 0 || count > length)
        return AVERROR(EIO);
    (*env)->GetByteArrayRegion(env, bridge->bytes, 0, count, (jbyte *) buffer);
    return (*env)->ExceptionCheck(env) ? AVERROR_EXIT : count;
}

static int write_output(void *opaque, const uint8_t *buffer, int size)
{
    Bridge *bridge = opaque;
    JNIEnv *env = bridge->env;
    for (int position = 0; position < size;) {
        if ((*env)->ExceptionCheck(env))
            return AVERROR_EXIT;
        const int count = size - position < IO_CAPACITY ? size - position : IO_CAPACITY;
        (*env)->SetByteArrayRegion(env, bridge->bytes, 0, count, (const jbyte *) buffer + position);
        if ((*env)->ExceptionCheck(env))
            return AVERROR_EXIT;
        (*env)->CallVoidMethod(env, bridge->callbacks, bridge->write, bridge->bytes, count);
        position += count;
    }
    return (*env)->ExceptionCheck(env) ? AVERROR_EXIT : size;
}

static int64_t seek_bridge(Bridge *bridge, jmethodID action, int64_t offset, int whence)
{
    JNIEnv *env = bridge->env;
    int mode = whence & ~AVSEEK_FORCE;
    if (mode != SEEK_SET && mode != SEEK_CUR && mode != SEEK_END && mode != AVSEEK_SIZE)
        return AVERROR(EINVAL);
    if ((*env)->ExceptionCheck(env))
        return AVERROR_EXIT;
    jlong position = (*env)->CallLongMethod(env, bridge->callbacks, action, (jlong) offset, (jint) mode);
    return (*env)->ExceptionCheck(env) ? AVERROR_EXIT : position;
}

static int64_t seek_input(void *opaque, int64_t offset, int whence)
{
    Bridge *bridge = opaque;
    return seek_bridge(bridge, bridge->seek_input, offset, whence);
}

static int64_t seek_output(void *opaque, int64_t offset, int whence)
{
    Bridge *bridge = opaque;
    return seek_bridge(bridge, bridge->seek_output, offset, whence);
}

static int interrupt_audio(void *opaque)
{
    Bridge *bridge = opaque;
    JNIEnv *env = bridge->env;
    if ((*env)->ExceptionCheck(env))
        return 1;
    (*env)->CallVoidMethod(env, bridge->callbacks, bridge->active);
    return (*env)->ExceptionCheck(env);
}

static AVIOContext *make_io(Bridge *bridge, int write)
{
    uint8_t *buffer = av_malloc(IO_CAPACITY);
    if (!buffer)
        return NULL;
    AVIOContext *context = avio_alloc_context(buffer, IO_CAPACITY, write, bridge,
        write ? NULL : read_input, write ? write_output : NULL, write ? seek_output : seek_input);
    if (!context)
        av_free(buffer);
    return context;
}

static void close_io(AVIOContext **context)
{
    if (*context) {
        av_freep(&(*context)->buffer);
        avio_context_free(context);
    }
}

static const char *output_muxer(enum OutputType output)
{
    switch (output) {
    case OUTPUT_MP3: return "mp3";
    case OUTPUT_FLAC: return "flac";
    case OUTPUT_WAV: return "wav";
    case OUTPUT_M4A: return "ipod";
    }
    return NULL;
}

static int can_copy(enum AVCodecID codec, enum OutputType output)
{
    switch (output) {
    case OUTPUT_MP3: return codec == AV_CODEC_ID_MP3;
    case OUTPUT_FLAC: return codec == AV_CODEC_ID_FLAC;
    case OUTPUT_WAV:
        return codec == AV_CODEC_ID_PCM_U8 || codec == AV_CODEC_ID_PCM_S16LE ||
               codec == AV_CODEC_ID_PCM_S24LE || codec == AV_CODEC_ID_PCM_S32LE ||
               codec == AV_CODEC_ID_PCM_F32LE || codec == AV_CODEC_ID_PCM_F64LE;
    case OUTPUT_M4A: return codec == AV_CODEC_ID_AAC || codec == AV_CODEC_ID_ALAC;
    }
    return 0;
}

static int copy_audio(Bridge *bridge, AVFormatContext *input, AVStream *source, AVFormatContext *output)
{
    AVStream *stream = avformat_new_stream(output, NULL);
    if (!stream || avcodec_parameters_copy(stream->codecpar, source->codecpar) < 0)
        return OUTPUT_ERROR;
    stream->codecpar->codec_tag = 0;
    stream->time_base = source->time_base;
    if (av_dict_copy(&stream->metadata, source->metadata, 0) < 0 || avformat_write_header(output, NULL) < 0)
        return OUTPUT_ERROR;
    AVPacket *packet = av_packet_alloc();
    if (!packet)
        return OUTPUT_ERROR;
    int result = OK;
    int count = 0;
    int read;
    while ((read = av_read_frame(input, packet)) >= 0) {
        if (interrupt_audio(bridge)) {
            result = INPUT_ERROR;
            break;
        }
        if (packet->stream_index == source->index) {
            av_packet_rescale_ts(packet, source->time_base, stream->time_base);
            packet->stream_index = stream->index;
            packet->pos = -1;
            count = 1;
            if (av_interleaved_write_frame(output, packet) < 0) {
                result = OUTPUT_ERROR;
                break;
            }
        }
        av_packet_unref(packet);
    }
    if (result == OK && (read != AVERROR_EOF || !count))
        result = INPUT_ERROR;
    if (result == OK && av_write_trailer(output) < 0)
        result = OUTPUT_ERROR;
    av_packet_free(&packet);
    return result;
}

typedef struct {
    Bridge *bridge;
    AVFormatContext *muxer;
    AVStream *stream;
    AVCodecContext *encoder;
    AVAudioFifo *fifo;
    SwrContext *resampler;
    AVChannelLayout source_layout;
    enum AVSampleFormat source_format;
    int source_rate;
    int64_t samples_written;
    AVPacket *packet;
} Transcode;

static int sample_bits(AVCodecContext *decoder, AVFrame *first)
{
    int bits = decoder->bits_per_raw_sample;
    return bits > 0 ? bits : av_get_bytes_per_sample(first->format) * 8;
}

static enum AVCodecID wave_encoder(AVCodecContext *decoder, AVFrame *first)
{
    enum AVSampleFormat format = av_get_packed_sample_fmt(first->format);
    if (format == AV_SAMPLE_FMT_FLT)
        return AV_CODEC_ID_PCM_F32LE;
    if (format == AV_SAMPLE_FMT_DBL)
        return AV_CODEC_ID_PCM_F64LE;
    int bits = sample_bits(decoder, first);
    if (bits <= 8)
        return AV_CODEC_ID_PCM_U8;
    if (bits <= 16)
        return AV_CODEC_ID_PCM_S16LE;
    if (bits <= 24)
        return AV_CODEC_ID_PCM_S24LE;
    return AV_CODEC_ID_PCM_S32LE;
}

static int closest_rate(const AVCodec *codec, int rate)
{
    const void *supported = NULL;
    int count = 0;
    if (avcodec_get_supported_config(NULL, codec, AV_CODEC_CONFIG_SAMPLE_RATE, 0, &supported, &count) < 0)
        return 0;
    if (!supported || !count)
        return rate;
    const int *rates = supported;
    int selected = rates[0];
    for (int i = 1; i < count; i++) {
        int candidate = rates[i] - rate;
        int current = selected - rate;
        if (abs(candidate) < abs(current) || (abs(candidate) == abs(current) && candidate > current))
            selected = rates[i];
    }
    return selected;
}

static int start_encoder(Transcode *transcode, AVCodecContext *decoder, AVStream *input_stream,
                         AVFrame *first, enum OutputType output)
{
    int channels = first->ch_layout.nb_channels;
    if (channels < 1 || channels > 32 || first->sample_rate < 1 || first->sample_rate > 768000 ||
        av_get_bytes_per_sample(first->format) <= 0)
        return UNSUPPORTED_AUDIO;
    if (first->ch_layout.order == AV_CHANNEL_ORDER_UNSPEC)
        av_channel_layout_default(&transcode->source_layout, channels);
    else if (av_channel_layout_copy(&transcode->source_layout, &first->ch_layout) < 0)
        return OUTPUT_ERROR;
    enum AVCodecID id;
    enum AVSampleFormat format;
    int bits = sample_bits(decoder, first);
    switch (output) {
    case OUTPUT_MP3: id = AV_CODEC_ID_MP3; format = AV_SAMPLE_FMT_FLTP; break;
    case OUTPUT_FLAC: id = AV_CODEC_ID_FLAC; format = bits > 16 ? AV_SAMPLE_FMT_S32 : AV_SAMPLE_FMT_S16; break;
    case OUTPUT_WAV:
        id = wave_encoder(decoder, first);
        switch (id) {
        case AV_CODEC_ID_PCM_U8: format = AV_SAMPLE_FMT_U8; break;
        case AV_CODEC_ID_PCM_S16LE: format = AV_SAMPLE_FMT_S16; break;
        case AV_CODEC_ID_PCM_F32LE: format = AV_SAMPLE_FMT_FLT; break;
        case AV_CODEC_ID_PCM_F64LE: format = AV_SAMPLE_FMT_DBL; break;
        default: format = AV_SAMPLE_FMT_S32; break;
        }
        break;
    case OUTPUT_M4A: id = AV_CODEC_ID_AAC; format = AV_SAMPLE_FMT_FLTP; break;
    default: return OUTPUT_ERROR;
    }
    const AVCodec *codec = avcodec_find_encoder(id);
    if (!codec)
        return OUTPUT_ERROR;
    AVCodecContext *encoder = transcode->encoder = avcodec_alloc_context3(codec);
    if (!encoder)
        return OUTPUT_ERROR;
    encoder->sample_rate = closest_rate(codec, first->sample_rate);
    if (!encoder->sample_rate)
        return OUTPUT_ERROR;
    encoder->time_base = (AVRational) {1, encoder->sample_rate};
    encoder->sample_fmt = format;
    if (output == OUTPUT_MP3 && channels > 2)
        av_channel_layout_default(&encoder->ch_layout, 2);
    else if (av_channel_layout_copy(&encoder->ch_layout, &transcode->source_layout) < 0)
        return OUTPUT_ERROR;
    if (output == OUTPUT_FLAC) {
        encoder->bits_per_raw_sample = bits > 24 ? 32 : (bits > 16 ? 24 : 16);
        encoder->strict_std_compliance = FF_COMPLIANCE_EXPERIMENTAL;
    } else if (output == OUTPUT_MP3) {
        encoder->flags |= AV_CODEC_FLAG_QSCALE;
        encoder->global_quality = 2 * FF_QP2LAMBDA;
    } else if (output == OUTPUT_M4A) {
        encoder->bit_rate = 96000LL * channels;
    }
    if (transcode->muxer->oformat->flags & AVFMT_GLOBALHEADER)
        encoder->flags |= AV_CODEC_FLAG_GLOBAL_HEADER;
    if (avcodec_open2(encoder, codec, NULL) < 0)
        return UNSUPPORTED_AUDIO;
    transcode->stream = avformat_new_stream(transcode->muxer, NULL);
    if (!transcode->stream || avcodec_parameters_from_context(transcode->stream->codecpar, encoder) < 0)
        return OUTPUT_ERROR;
    transcode->stream->time_base = encoder->time_base;
    if (av_dict_copy(&transcode->stream->metadata, input_stream->metadata, 0) < 0)
        return OUTPUT_ERROR;
    if (swr_alloc_set_opts2(&transcode->resampler, &encoder->ch_layout, encoder->sample_fmt, encoder->sample_rate,
                            &transcode->source_layout, first->format, first->sample_rate, 0, NULL) < 0 ||
        swr_init(transcode->resampler) < 0)
        return OUTPUT_ERROR;
    transcode->fifo = av_audio_fifo_alloc(encoder->sample_fmt, encoder->ch_layout.nb_channels, 1);
    if (!transcode->fifo)
        return OUTPUT_ERROR;
    transcode->source_format = first->format;
    transcode->source_rate = first->sample_rate;
    return avformat_write_header(transcode->muxer, NULL) < 0 ? OUTPUT_ERROR : OK;
}

static AVFrame *samples_frame(const AVCodecContext *encoder, int samples)
{
    AVFrame *frame = av_frame_alloc();
    if (!frame)
        return NULL;
    frame->format = encoder->sample_fmt;
    frame->sample_rate = encoder->sample_rate;
    frame->nb_samples = samples;
    if (av_channel_layout_copy(&frame->ch_layout, &encoder->ch_layout) < 0 || av_frame_get_buffer(frame, 0) < 0)
        av_frame_free(&frame);
    return frame;
}

static int encode_frame(Transcode *transcode, AVFrame *frame)
{
    if (interrupt_audio(transcode->bridge))
        return INPUT_ERROR;
    if (avcodec_send_frame(transcode->encoder, frame) < 0)
        return OUTPUT_ERROR;
    int result;
    while ((result = avcodec_receive_packet(transcode->encoder, transcode->packet)) >= 0) {
        AVPacket *packet = transcode->packet;
        av_packet_rescale_ts(packet, transcode->encoder->time_base, transcode->stream->time_base);
        packet->stream_index = transcode->stream->index;
        if (av_interleaved_write_frame(transcode->muxer, packet) < 0) {
            av_packet_unref(packet);
            return OUTPUT_ERROR;
        }
        av_packet_unref(packet);
    }
    return result == AVERROR(EAGAIN) || result == AVERROR_EOF ? OK : OUTPUT_ERROR;
}

static int drain_fifo(Transcode *transcode, int finish)
{
    const int preferred = transcode->encoder->frame_size ? transcode->encoder->frame_size : 4096;
    while (av_audio_fifo_size(transcode->fifo) >= preferred || (finish && av_audio_fifo_size(transcode->fifo))) {
        int available = av_audio_fifo_size(transcode->fifo);
        int count = available < preferred ? available : preferred;
        AVFrame *frame = samples_frame(transcode->encoder, count);
        if (!frame)
            return OUTPUT_ERROR;
        int result = OUTPUT_ERROR;
        if (av_audio_fifo_read(transcode->fifo, (void **) frame->extended_data, count) == count) {
            frame->pts = transcode->samples_written;
            transcode->samples_written += count;
            result = encode_frame(transcode, frame);
        }
        av_frame_free(&frame);
        if (result != OK)
            return result;
    }
    return OK;
}

static int push_samples(Transcode *transcode, AVFrame *input)
{
    const int samples = input ? input->nb_samples : 0;
    int capacity = swr_get_out_samples(transcode->resampler, samples);
    if (capacity < 0 || capacity > MAX_SAMPLES)
        return UNSUPPORTED_AUDIO;
    if (capacity == 0)
        return OK;
    AVFrame *frame = samples_frame(transcode->encoder, capacity);
    if (!frame)
        return OUTPUT_ERROR;
    const uint8_t **source = input ? (const uint8_t **) input->extended_data : NULL;
    int converted = swr_convert(transcode->resampler, frame->extended_data, capacity, source, samples);
    int result = converted >= 0 ? OK : OUTPUT_ERROR;
    if (converted > 0) {
        result = av_audio_fifo_write(transcode->fifo, (void **) frame->extended_data, converted) == converted
            ? drain_fifo(transcode, !input) : OUTPUT_ERROR;
    }
    av_frame_free(&frame);
    return result;
}

static int decode_packet(Transcode *transcode, AVCodecContext *decoder, AVStream *stream, AVPacket *packet,
                         AVFrame *frame, enum OutputType output)
{
    if (avcodec_send_packet(decoder, packet) < 0)
        return INPUT_ERROR;
    int decoded;
    while ((decoded = avcodec_receive_frame(decoder, frame)) >= 0) {
        int result = OK;
        if (!transcode->encoder)
            result = start_encoder(transcode, decoder, stream, frame, output);
        if (result == OK && (frame->format != transcode->source_format ||
            frame->sample_rate != transcode->source_rate || frame->nb_samples < 1 || frame->nb_samples > MAX_SAMPLES ||
            frame->ch_layout.nb_channels != transcode->source_layout.nb_channels ||
            (frame->ch_layout.order != AV_CHANNEL_ORDER_UNSPEC &&
             av_channel_layout_compare(&frame->ch_layout, &transcode->source_layout) != 0)))
            result = UNSUPPORTED_AUDIO;
        if (result == OK)
            result = push_samples(transcode, frame);
        av_frame_unref(frame);
        if (result != OK)
            return result;
    }
    return decoded == AVERROR(EAGAIN) || decoded == AVERROR_EOF ? OK : INPUT_ERROR;
}

static int transcode_audio(Bridge *bridge, AVFormatContext *input, AVStream *stream,
                           AVFormatContext *output, enum OutputType type)
{
    const AVCodec *codec = avcodec_find_decoder(stream->codecpar->codec_id);
    if (!codec)
        return UNSUPPORTED_AUDIO;
    AVCodecContext *decoder = avcodec_alloc_context3(codec);
    AVFrame *frame = av_frame_alloc();
    AVPacket *packet = av_packet_alloc();
    Transcode transcode = {.bridge = bridge, .muxer = output, .packet = av_packet_alloc()};
    int result = INPUT_ERROR;
    if (!decoder || !frame || !packet || !transcode.packet ||
        avcodec_parameters_to_context(decoder, stream->codecpar) < 0 ||
        avcodec_open2(decoder, codec, NULL) < 0)
        goto done;
    int read;
    while ((read = av_read_frame(input, packet)) >= 0) {
        result = packet->stream_index == stream->index
            ? decode_packet(&transcode, decoder, stream, packet, frame, type) : OK;
        av_packet_unref(packet);
        if (result != OK)
            goto done;
    }
    result = read == AVERROR_EOF ? decode_packet(&transcode, decoder, stream, NULL, frame, type) : INPUT_ERROR;
    if (result == OK && !transcode.encoder)
        result = INPUT_ERROR;
    if (result == OK)
        result = push_samples(&transcode, NULL);
    if (result == OK)
        result = drain_fifo(&transcode, 1);
    if (result == OK)
        result = encode_frame(&transcode, NULL);
    if (result == OK && (!transcode.samples_written || av_write_trailer(output) < 0))
        result = OUTPUT_ERROR;
done:
    avcodec_free_context(&decoder);
    avcodec_free_context(&transcode.encoder);
    swr_free(&transcode.resampler);
    av_audio_fifo_free(transcode.fifo);
    av_channel_layout_uninit(&transcode.source_layout);
    av_frame_free(&frame);
    av_packet_free(&packet);
    av_packet_free(&transcode.packet);
    return result;
}

static int convert(Bridge *bridge, enum OutputType output_type)
{
    int result = INPUT_ERROR;
    AVFormatContext *input = avformat_alloc_context();
    AVFormatContext *output = NULL;
    AVIOContext *input_io = make_io(bridge, 0);
    AVIOContext *output_io = make_io(bridge, 1);
    if (!input || !input_io || !output_io)
        goto done;
    input->pb = input_io;
    input->flags |= AVFMT_FLAG_CUSTOM_IO;
    input->interrupt_callback = (AVIOInterruptCB) {interrupt_audio, bridge};
    if (avformat_open_input(&input, NULL, NULL, NULL) < 0)
        goto done;
    if (avformat_find_stream_info(input, NULL) < 0)
        goto done;
    int index = av_find_best_stream(input, AVMEDIA_TYPE_AUDIO, -1, -1, NULL, 0);
    if (index < 0) {
        result = NO_AUDIO;
        goto done;
    }
    AVStream *source = input->streams[index];
    if (avformat_alloc_output_context2(&output, NULL, output_muxer(output_type), NULL) < 0) {
        result = OUTPUT_ERROR;
        goto done;
    }
    output->pb = output_io;
    output->flags |= AVFMT_FLAG_CUSTOM_IO | AVFMT_FLAG_BITEXACT;
    if ((output_type == OUTPUT_WAV && av_opt_set(output->priv_data, "rf64", "auto", 0) < 0) ||
        av_dict_copy(&output->metadata, input->metadata, 0) < 0) {
        result = OUTPUT_ERROR;
        goto done;
    }
    result = can_copy(source->codecpar->codec_id, output_type)
        ? copy_audio(bridge, input, source, output) : transcode_audio(bridge, input, source, output, output_type);
    if (result == OK) {
        avio_flush(output_io);
        if (output_io->error < 0)
            result = OUTPUT_ERROR;
    }
done:
    avformat_close_input(&input);
    avformat_free_context(output);
    close_io(&input_io);
    close_io(&output_io);
    return result;
}

JNIEXPORT jint JNICALL Java_com_lunaexplorer_app_storage_NativeAudio_encode(
    JNIEnv *env, jobject self, jobject callbacks, jint output)
{
    (void) self;
    if (output < OUTPUT_MP3 || output > OUTPUT_M4A)
        return OUTPUT_ERROR;
    jclass type = (*env)->GetObjectClass(env, callbacks);
    if (!type)
        return OUTPUT_ERROR;
    Bridge bridge = {.env = env, .callbacks = callbacks};
    bridge.read = (*env)->GetMethodID(env, type, "read", "([BI)I");
    bridge.write = (*env)->GetMethodID(env, type, "write", "([BI)V");
    bridge.seek_input = (*env)->GetMethodID(env, type, "seekInput", "(JI)J");
    bridge.seek_output = (*env)->GetMethodID(env, type, "seekOutput", "(JI)J");
    bridge.active = (*env)->GetMethodID(env, type, "ensureActive", "()V");
    if ((*env)->ExceptionCheck(env))
        return OUTPUT_ERROR;
    bridge.bytes = (*env)->NewByteArray(env, IO_CAPACITY);
    if (!bridge.bytes)
        return OUTPUT_ERROR;
    return convert(&bridge, output);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved)
{
    (void) vm;
    (void) reserved;
    av_log_set_level(AV_LOG_QUIET);
    return JNI_VERSION_1_6;
}
