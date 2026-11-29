#include <dirent.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>

#include "ass_fontselect.h"

typedef struct system_face {
    struct system_face *next;
    FT_Library library;
    FT_Face face;
    char *path;
    char *family;
    int index;
} SystemFace;

typedef struct {
    SystemFace *faces;
} SystemFonts;

static void destroy_face(void *opaque)
{
    SystemFace *font = opaque;
    if (font->face)
        FT_Done_Face(font->face);
    free(font->path);
    free(font->family);
    free(font);
}

static bool check_glyph(void *opaque, uint32_t codepoint)
{
    SystemFace *font = opaque;
    if (!codepoint)
        return true;
    if (!font->face && FT_New_Face(font->library, font->path, font->index, &font->face))
        return false;
    return FT_Get_Char_Index(font->face, codepoint) != 0;
}

static void substitute(void *opaque, const char *name, ASS_FontProviderMetaData *meta)
{
    (void) opaque;
#if defined(__ANDROID__)
    const char *sans = "Roboto";
    const char *serif = "Noto Serif";
    const char *mono = "Droid Sans Mono";
#else
    const char *sans = "Liberation Sans";
    const char *serif = "Liberation Serif";
    const char *mono = "Liberation Mono";
#endif
    const ASS_FontMapping mappings[] = {
        { "sans-serif", sans }, { "Arial", sans }, { "Helvetica", sans },
        { "serif", serif }, { "Times New Roman", serif },
        { "monospace", mono }, { "Courier New", mono },
    };
    ass_map_font(mappings, sizeof mappings / sizeof mappings[0], name, meta);
}

static char *fallback(void *opaque, ASS_Library *library, const char *family, uint32_t codepoint)
{
    (void) library;
    (void) family;
    const SystemFonts *fonts = opaque;
    for (SystemFace *font = fonts->faces; font; font = font->next)
        if (check_glyph(font, codepoint))
            return strdup(font->family);
    return NULL;
}

static void load_file(SystemFonts *fonts, ASS_FontProvider *provider, FT_Library library, const char *path)
{
    FT_Face face;
    if (FT_New_Face(library, path, 0, &face))
        return;
    const long count = face->num_faces < 64 ? face->num_faces : 64;
    for (int i = 0; i < count; i++) {
        if (i > 0 && FT_New_Face(library, path, i, &face))
            continue;
        SystemFace *font = face->family_name ? calloc(1, sizeof *font) : NULL;
        if (font) {
            font->path = strdup(path);
            font->family = strdup(face->family_name);
            font->library = library;
            font->index = i;
        }
        FT_Done_Face(face);
        if (!font)
            continue;
        if (!font->path || !font->family) {
            destroy_face(font);
            continue;
        }
        ASS_FontProviderMetaData meta = { .extended_family = font->family };
        if (ass_font_provider_add_font(provider, &meta, font->path, i, font)) {
            font->next = fonts->faces;
            fonts->faces = font;
        }
    }
}

static void load_directory(SystemFonts *fonts, ASS_FontProvider *provider, FT_Library library, const char *path)
{
    DIR *directory = opendir(path);
    if (!directory)
        return;
    struct dirent *entry;
    while ((entry = readdir(directory))) {
        const char *extension = strrchr(entry->d_name, '.');
        if (!extension || (strcasecmp(extension, ".ttf") && strcasecmp(extension, ".otf") &&
                           strcasecmp(extension, ".ttc") && strcasecmp(extension, ".otc")))
            continue;
        char filename[PATH_MAX];
        int length = snprintf(filename, sizeof filename, "%s/%s", path, entry->d_name);
        if (length > 0 && (size_t) length < sizeof filename)
            load_file(fonts, provider, library, filename);
    }
    closedir(directory);
}

ASS_FontProvider *luna_ass_fonts(ASS_Library *library, ASS_FontSelector *selector, const char *config, FT_Library freetype)
{
    (void) library;
    (void) config;
    ASS_FontProviderFuncs callbacks = {
        .check_glyph = check_glyph,
        .destroy_font = destroy_face,
        .destroy_provider = free,
        .get_substitutions = substitute,
        .get_fallback = fallback,
    };
    SystemFonts *fonts = calloc(1, sizeof *fonts);
    if (!fonts)
        return NULL;
    ASS_FontProvider *provider = ass_font_provider_new(selector, &callbacks, fonts);
    if (!provider) {
        free(fonts);
        return NULL;
    }
#ifdef __ANDROID__
    const char *paths[] = { "/system/fonts", "/system_ext/fonts", "/product/fonts" };
#else
    const char *paths[] = { "/usr/share/fonts/liberation-sans-fonts", "/usr/share/fonts/liberation-serif-fonts",
        "/usr/share/fonts/liberation-mono-fonts", "/usr/share/fonts/truetype/liberation2" };
#endif
    for (size_t i = 0; i < sizeof paths / sizeof paths[0]; i++)
        load_directory(fonts, provider, freetype, paths[i]);
    return provider;
}
