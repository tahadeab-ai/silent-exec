/* Frozen host CPU fixture; no Android entrypoint, network, or transcript logging. */
#define _POSIX_C_SOURCE 200809L
#include "tinyasr.h"
#include <errno.h>
#include <math.h>
#include <signal.h>
#include <sys/prctl.h>
#include <sys/types.h>
#include <unistd.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define MAX_FLOAT_BYTES (15u * 16000u * 4u)
#define MAX_JSON_BYTES 32768u
#define CHUNK_SAMPLES 5120u

static int drain(tinyasr_file *file, FILE *output, size_t *written) {
    for (;;) {
        const char *line = tinyasr_file_next(file);
        if (!line) return 1;
        size_t n = strnlen(line, MAX_JSON_BYTES + 1u);
        if (!n || n > MAX_JSON_BYTES || n + 1u > MAX_JSON_BYTES - *written ||
            memchr(line, '\n', n) || memchr(line, '\r', n)) return 0;
        if (fwrite(line, 1, n, output) != n || fputc('\n', output) == EOF) return 0;
        *written += n + 1u;
    }
}

static int has_lang(const tinyasr_models *models, const char *wanted) {
    uint32_t n = tinyasr_lang_count(models);
    if (!n || n > 128u) return 0;
    for (uint32_t i = 0; i < n; ++i) {
        const char *lang = tinyasr_lang(models, i);
        if (lang && strcmp(lang, wanted) == 0) return 1;
    }
    return 0;
}

int main(int argc, char **argv) {
    if (argc != 7 || (strcmp(argv[3], "ar") && strcmp(argv[3], "en")) ||
        tinyasr_version() != 10u || sizeof(float) != 4u) return 10;
    char *end = NULL;
    errno = 0;
    long supervisor = strtol(argv[6], &end, 10);
    int death_signal = 0;
    if (errno || !end || *end || supervisor <= 0 || supervisor != (long)getppid() ||
        getsid(0) != getpid() || getpgid(0) != getpid() ||
        prctl(PR_GET_PDEATHSIG, &death_signal, 0L, 0L, 0L) || death_signal != SIGKILL) return 13;
    const uint16_t endian = 1;
    if (*(const uint8_t *)&endian != 1u) return 11;

    int result = 12;
    FILE *pcm = NULL, *output = NULL;
    tinyasr_models *models = NULL;
    tinyasr_file *file = NULL;
    char error[256] = {0};
    float buffer[CHUNK_SAMPLES];
    size_t written = 0;
    pcm = fopen(argv[4], "rb");
    if (!pcm || fseek(pcm, 0, SEEK_END)) goto cleanup;
    long bytes = ftell(pcm);
    if (bytes <= 0 || bytes > (long)MAX_FLOAT_BYTES || bytes % 4 || fseek(pcm, 0, SEEK_SET))
        goto cleanup;
    models = tinyasr_load_file(argv[1], argv[2], error, sizeof error);
    if (!models || !has_lang(models, argv[3]) ||
        (!strcmp(argv[3], "ar") && !has_lang(models, "ar-YE"))) goto cleanup;
    uint32_t chunk_ms = tinyasr_chunk_ms(models);
    if (!chunk_ms || chunk_ms > 2000u) goto cleanup;
    tinyasr_set_threads(models, 4);
    /* Exactly one fixed language, full-context beam 4, no context bias. */
    file = tinyasr_file_new(models, argv[3], 4, error, sizeof error);
    if (!file || !tinyasr_file_lang(file) || strcmp(tinyasr_file_lang(file), argv[3]))
        goto cleanup;
    output = fopen(argv[5], "wx");
    if (!output) goto cleanup;
    size_t remaining = (size_t)bytes / sizeof(float);
    while (remaining) {
        size_t n = remaining > CHUNK_SAMPLES ? CHUNK_SAMPLES : remaining;
        if (fread(buffer, sizeof(float), n, pcm) != n) goto cleanup;
        for (size_t i = 0; i < n; ++i)
            if (!isfinite(buffer[i]) || buffer[i] < -1.0f || buffer[i] > 1.0f) goto cleanup;
        tinyasr_file_push(file, buffer, n);
        if (!drain(file, output, &written)) goto cleanup;
        remaining -= n;
    }
    if (fgetc(pcm) != EOF || ferror(pcm)) goto cleanup;
    tinyasr_file_finish(file);
    if (!drain(file, output, &written) || fflush(output)) goto cleanup;
    if (fclose(output)) { output = NULL; goto cleanup; }
    output = NULL;
    /* Only bounded numeric metadata is emitted; native errors remain private. */
    printf("TINYASR_DRIVER_OK abi=10 threads=4 beam=4 owned_session=1 pdeathsig=9 chunk_ms=%u lang=%s\n", chunk_ms, argv[3]);
    result = 0;

cleanup:
    if (output) fclose(output);
    if (pcm) fclose(pcm);
    if (file) tinyasr_file_free(file);
    if (models) tinyasr_free(models);
    return result;
}
