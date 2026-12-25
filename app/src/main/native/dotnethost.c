/*
 * Native .NET host launcher for Android 10+ (API 29+) W^X compliance.
 *
 * Adapted from Pocketfin's dotnethost.c (GPL-3.0).
 * When an app targets API 29 or newer, Android blocks execve() on writable
 * application data directories. Because the stock dotnet binary resolves its
 * runtime relative to argv[0], this launcher lives inside nativeLibraryDir
 * (packaged as libdotnethost.so) and invokes libhostfxr.so directly from the
 * extracted runtime root.
 *
 * Usage: libdotnethost.so <dotnet_root> <libhostfxr.so> <app.dll> [app args...]
 */
#include <dlfcn.h>
#include <stdio.h>
#include <string.h>

typedef int (*hostfxr_main_startupinfo_fn)(
        int argc,
        const char **argv,
        const char *host_path,
        const char *dotnet_root,
        const char *app_path);

int main(int argc, const char **argv) {
    if (argc < 4 || !argv[1] || !argv[2] || !argv[3]
            || argv[1][0] == '\0' || argv[2][0] == '\0' || argv[3][0] == '\0') {
        fprintf(stderr, "usage: %s <dotnet_root> <libhostfxr.so> <app.dll> [args...]\n",
                (argc > 0 && argv[0]) ? argv[0] : "libdotnethost.so");
        return 2;
    }

    const char *self = argv[0];
    const char *root = argv[1];
    const char *hostfxr_path = argv[2];
    const char *app_path = argv[3];

    void *lib = dlopen(hostfxr_path, RTLD_NOW);
    if (!lib) {
        fprintf(stderr, "libdotnethost: dlopen(%s) failed: %s\n", hostfxr_path, dlerror());
        return 3;
    }

    hostfxr_main_startupinfo_fn run =
            (hostfxr_main_startupinfo_fn) dlsym(lib, "hostfxr_main_startupinfo");
    if (!run) {
        fprintf(stderr, "libdotnethost: hostfxr_main_startupinfo not found in %s: %s\n",
                hostfxr_path, dlerror());
        dlclose(lib);
        return 4;
    }

    /* Replace app slot with self so the managed app sees: [launcher, app args...]. */
    argv[3] = self;
    return run(argc - 3, argv + 3, self, root, app_path);
}
