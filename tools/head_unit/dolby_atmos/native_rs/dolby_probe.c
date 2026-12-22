#include <dlfcn.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#define AUDIO_EFFECT_LIBRARY_TAG 0x41454C54U /* 'AELT' */
#define EFFECT_LIBRARY_API_VERSION_2_0 0x00020000U

typedef struct {
    uint32_t timeLow;
    uint16_t timeMid;
    uint16_t timeHiAndVersion;
    uint16_t clockSeq;
    uint8_t  node[6];
} effect_uuid_t;

typedef struct {
    effect_uuid_t type;
    effect_uuid_t uuid;
    uint32_t apiVersion;
    uint32_t flags;
    uint16_t cpuLoad;
    uint16_t memoryUsage;
    char name[64];
    char implementor[64];
} effect_descriptor_t;

typedef struct {
    uint32_t tag;
    uint32_t version;
    const char *name;
    const char *implementor;
    int32_t (*query_num_effects)(uint32_t *pNumEffects);
    int32_t (*query_effect)(uint32_t index, effect_descriptor_t *pDescriptor);
    int32_t (*create_effect)(const effect_uuid_t *uuid, int32_t sessionId, int32_t ioId, void **pHandle);
    int32_t (*release_effect)(void *handle);
    int32_t (*get_descriptor)(const effect_uuid_t *uuid, effect_descriptor_t *pDescriptor);
} audio_effect_library_v2_t;

int main(int argc, char **argv) {
    const char *path = (argc > 1) ? argv[1] : "/system/lib/soundfx/libdlbatmos_v2.so";
    void *h = dlopen(path, RTLD_NOW | RTLD_LOCAL);
    if (!h) {
        fprintf(stderr, "DOLBY_V2_PROBE_FAIL dlopen(%s): %s\n", path, dlerror());
        return 1;
    }
    const audio_effect_library_v2_t *aeli =
        (const audio_effect_library_v2_t *)dlsym(h, "AELI");
    if (!aeli) {
        fprintf(stderr, "DOLBY_V2_PROBE_FAIL dlsym(AELI): %s\n", dlerror());
        return 2;
    }
    if (aeli->tag != AUDIO_EFFECT_LIBRARY_TAG || aeli->version != EFFECT_LIBRARY_API_VERSION_2_0) {
        fprintf(stderr, "DOLBY_V2_PROBE_FAIL bad header tag=0x%08x version=0x%08x\n",
                aeli->tag, aeli->version);
        return 3;
    }
    uint32_t n = 0;
    int32_t rc = aeli->query_num_effects(&n);
    if (rc != 0 || n == 0) {
        fprintf(stderr, "DOLBY_V2_PROBE_FAIL query_num_effects rc=%d n=%u\n", rc, n);
        return 4;
    }
    effect_descriptor_t desc;
    memset(&desc, 0, sizeof(desc));
    rc = aeli->query_effect(0, &desc);
    if (rc != 0) {
        fprintf(stderr, "DOLBY_V2_PROBE_FAIL query_effect(0) rc=%d\n", rc);
        return 5;
    }
    desc.name[63] = '\0';
    desc.implementor[63] = '\0';
    printf("DOLBY_V2_PROBE_OK name=%s impl=%s api=0x%08x flags=0x%08x count=%u\n",
           desc.name, desc.implementor, desc.apiVersion, desc.flags, n);
    return 0;
}
