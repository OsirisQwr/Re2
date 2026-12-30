/*
 * android_main.c - SDL3 entry on Android for Resident Evil 2 / Biohazard RE:2 (RE Engine, DX11).
 * SDLActivity calls SDL_main on its SDLThread with <game dir> <user dir>.
 */
#define _GNU_SOURCE
#include "game_id.h"
#include "w64.h"
#include "fault_access.h"
#include <SDL3/SDL.h>
#include <android/log.h>
#include <android/native_window.h>
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <signal.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/system_properties.h>
#include <ucontext.h>
#include <unistd.h>

void *hp_wsi_set_window(ANativeWindow *window);
int hp_wsi_has_window(void);
void hp_wsi_set_screen(uint32_t w, uint32_t h);
void hp_wsi_pause(int paused, int wait_ms);
void hp_dxvk_save_pipeline_cache(void) __attribute__((weak));
void re2LoadCustomVulkanDriver(const char *tempDir);
const char *re2GetVulkanDriverSummary(void);
const char *re2GetDetectedGpu(void);
void w64_user32_set_screen(int w, int h);
void w64_user32_post_input(uint32_t msg, uint64_t wp, uint64_t lp);
void w64_user32_key_state(int vk, int down);
void w64_user32_mouse_pos(int x, int y);
void w64_user32_raw_mouse(int dx, int dy, uint16_t buttons, int16_t wheel);
void w64_user32_key(int vk, int down);
void w64_user32_click(int x, int y);
void w64_user32_hold_frames(int n);
unsigned long hp_present_count(void);
void w64_xinput_set(int idx, int connected, uint16_t buttons, uint8_t lt, uint8_t rt,
                    int16_t lx, int16_t ly, int16_t rx, int16_t ry);

extern __thread uint8_t *w64_teb;
CPU *w64_cpu(void);
const char *w64_current_hostfn(void);
int w64_user32_mode(int i, int *w, int *h);

/* What exactly faulted: the guest registers in the log can be stale inside compiled code, the
 * ARM64 registers and instructions are not. */
static void log_fault_detail(const void *uc, const void *hpc, uint64_t gva)
{
#if defined(__aarch64__)
    const mcontext_t *mc = &((const ucontext_t *)uc)->uc_mcontext;
    for (int i = 0; i < 28; i += 4)
        w64_log("  x%d %#llx %#llx %#llx %#llx", i, (unsigned long long)mc->regs[i],
                (unsigned long long)mc->regs[i + 1], (unsigned long long)mc->regs[i + 2],
                (unsigned long long)mc->regs[i + 3]);
    if (!gva) return;                       /* only read around the pc when it is compiled code */
    const uint32_t *p = (const uint32_t *)hpc;
    w64_log("  arm64[pc-32..pc+12]: %08x %08x %08x %08x %08x %08x %08x %08x [%08x] %08x %08x %08x",
            p[-8], p[-7], p[-6], p[-5], p[-4], p[-3], p[-2], p[-1], p[0], p[1], p[2], p[3]);
    const uint8_t *g = (const uint8_t *)(uintptr_t)gva;
    for (int off = 0; off < 256; off += 32) {
        char hex[100];
        int n = 0;
        for (int i = 0; i < 32; i++) n += snprintf(hex + n, sizeof hex - (size_t)n, "%02x", g[off + i]);
        w64_log("  x86[%#llx] %s", (unsigned long long)(gva + (unsigned)off), hex);
    }
#else
    (void)uc; (void)hpc; (void)gva;
#endif
}

static void log_code(const char *tag, uint64_t a, int len)
{
    for (int off = 0; off < len; off += 32) {
        char hex[70];
        for (int i = 0; i < 32; i++) snprintf(hex + 2 * i, 3, "%02x", ((const uint8_t *)(uintptr_t)a)[off + i]);
        w64_log("[%s] x86[%#llx] %s", tag, (unsigned long long)(a + (unsigned)off), hex);
    }
}

/* A jump to a wrong address leaves no trace of where it came from. Log the raw guest stack and, for
 * each register that holds an object, the code of its virtual methods: one of them made the jump.
 * Every read goes through a pipe, which fails with EFAULT where a plain load would fault again. */
static int peek(int fd[2], uint64_t a, void *out, size_t n)
{
    return write(fd[1], (const void *)(uintptr_t)a, n) == (ssize_t)n && read(fd[0], out, n) == (ssize_t)n;
}

void w64_log_jump_source(CPU *c)
{
    int fd[2];
    if (pipe(fd)) return;
    uint64_t q[4];
    for (int off = 0; off < 0x100; off += 32)
        if (peek(fd, c->rsp + (unsigned)off, q, sizeof q))
            w64_log("[src-stack] rsp+%#x %#llx %#llx %#llx %#llx", off, (unsigned long long)q[0],
                    (unsigned long long)q[1], (unsigned long long)q[2], (unsigned long long)q[3]);
    const uint64_t obj[5] = { c->rbx, c->rsi, c->rbp, c->rcx, c->r9 };
    static const char *const name[5] = { "rbx", "rsi", "rbp", "rcx", "r9" };
    for (int r = 0; r < 5; r++) {
        uint64_t vt, fn, d[4];
        for (int off = 0; off < 64 && peek(fd, obj[r] + (unsigned)off, d, sizeof d); off += 32)
            w64_log("[src-data] %s+%#x %#llx %#llx %#llx %#llx", name[r], off, (unsigned long long)d[0],
                    (unsigned long long)d[1], (unsigned long long)d[2], (unsigned long long)d[3]);
        if (!peek(fd, obj[r], &vt, 8) || !w64_module_by_va(vt)) continue;
        for (int slot = 0; slot < 8 && peek(fd, vt + 8u * (unsigned)slot, &fn, 8); slot++) {
            w64_log("[src-vt] %s=%#llx vtable %#llx slot %#x -> %#llx", name[r], (unsigned long long)obj[r],
                    (unsigned long long)vt, slot * 8, (unsigned long long)fn);
            uint8_t code[32];
            if (slot < 3 || slot > 5 || !w64_module_by_va(fn)) continue;   /* slots 0x18, 0x20, 0x28 */
            for (int off = 0; off < 384 && peek(fd, fn + (unsigned)off, code, sizeof code); off += 32) {
                char hex[70];
                for (int i = 0; i < 32; i++) snprintf(hex + 2 * i, 3, "%02x", code[i]);
                w64_log("[src-code] x86[%#llx] %s", (unsigned long long)(fn + (unsigned)off), hex);
            }
        }
    }
    /* the code before each return address on the stack: how the program got here */
    for (int off = 0, found = 0; off < 0x300 && found < 8; off += 8) {
        uint64_t v;
        uint8_t code[32];
        if (!peek(fd, c->rsp + (unsigned)off, &v, 8) || !w64_module_by_va(v) || !w64_module_by_va(v - 160)) continue;
        for (int k = 0; k < 192 && peek(fd, v - 160 + (unsigned)k, code, sizeof code); k += 32) {
            char hex[70];
            for (int i = 0; i < 32; i++) snprintf(hex + 2 * i, 3, "%02x", code[i]);
            w64_log("[src-ret] %#llx x86[%#llx] %s", (unsigned long long)v, (unsigned long long)(v - 160 + (unsigned)k), hex);
        }
        found++;
    }
    close(fd[0]);
    close(fd[1]);
}

/* A fault inside compiled code: the function start says little, the synced rip and the memory
 * map around the bad address say what was being read. */
static void log_fault_context(const void *uc, uint64_t addr)
{
#if defined(__aarch64__)
    const mcontext_t *mc = &((const ucontext_t *)uc)->uc_mcontext;
    uint64_t want[3] = { addr, mc->regs[5], mc->regs[10] };
    for (int k = 0; k < 3; k++) {
        uint64_t len = 0;
        const char *how = w64_released_lookup(want[k], &len);
        if (how) w64_log("[fault-map] %#llx was released by %s (%#llx bytes)",
                         (unsigned long long)want[k], how, (unsigned long long)len);
        FILE *f = fopen("/proc/self/maps", "r");
        if (!f) return;
        char line[512], prev[512] = "";
        while (fgets(line, sizeof line, f)) {
            unsigned long long lo = 0, hi = 0;
            line[strcspn(line, "\n")] = 0;
            if (sscanf(line, "%llx-%llx", &lo, &hi) != 2) continue;
            if (want[k] < hi) {
                if (want[k] >= lo) w64_log("[fault-map] %#llx in %s", (unsigned long long)want[k], line);
                else w64_log("[fault-map] %#llx UNMAPPED, between [%s] and [%s]",
                             (unsigned long long)want[k], prev, line);
                break;
            }
            memcpy(prev, line, sizeof prev);
        }
        fclose(f);
    }
    if (w64_teb) {
        uint64_t pool = w64_cpu()->rdi;               /* RE4 allocator: base at +0x228, free head at +0x240 */
        if (w64_module_by_va(pool) && w64_module_by_va(pool + 0x248))
            for (int off = 0x218; off <= 0x240; off += 8)
                w64_log("[fault-pool] %#llx+%#x = %#llx", (unsigned long long)pool, off,
                        (unsigned long long)*(const uint64_t *)(uintptr_t)(pool + (unsigned)off));
        uint64_t sp = w64_cpu()->rsp, top = rd64((uint64_t)(uintptr_t)w64_teb + TEB_STACK_BASE);
        uint64_t blk = w64_cpu()->rsi;
        if (w64_module_by_va(blk) && w64_module_by_va(blk + 96)) log_code("fault-block", blk - 32, 128);
        for (int found = 0; found < 8 && sp + 8 <= top; sp += 8) {
            uint64_t v = rd64(sp);
            w64_module_t *cm = w64_module_by_va(v);
            if (cm && v > cm->base + 0x2000 && v < cm->base + cm->size - 64) { log_code("fault-call", v - 160, 192); found++; }
        }
        w64_log_jump_source(w64_cpu());
        uint64_t rip = w64_cpu()->rip;
        w64_module_t *m = w64_module_by_va(rip);
        if (m && rip >= m->base + 0x1060 && rip + 64 <= m->base + m->size)
            for (uint64_t a = rip - 96; a < rip + 64; a += 32) {
                char hex[70];
                for (int i = 0; i < 32; i++) snprintf(hex + 2 * i, 3, "%02x", ((const uint8_t *)(uintptr_t)a)[i]);
                w64_log("[fault-rip] x86[%#llx] %s", (unsigned long long)a, hex);
            }
    }
#else
    (void)uc; (void)addr;
#endif
}

/* RE4 code watch. The game image ends up with heap data written over its code (jump tables there
 * then send the game to addresses such as 0x141000000). Keep .text read-only: the first write to
 * each page faults, is logged with who did it, the page is made writable again and the write is
 * retried, so the game behaves as before. */
static uint64_t g_code_lo, g_code_hi, g_code_page;
static void code_watch_arm(uint64_t lo, uint64_t hi)
{
    uint64_t pg = (uint64_t)sysconf(_SC_PAGESIZE);
    lo = (lo + pg - 1) & ~(pg - 1);
    hi &= ~(pg - 1);
    if (mprotect((void *)(uintptr_t)lo, hi - lo, PROT_READ)) { w64_log("[code-watch] mprotect failed, not armed"); return; }
    g_code_page = pg; g_code_lo = lo; g_code_hi = hi;
    w64_log("[code-watch] armed %#llx..%#llx", (unsigned long long)lo, (unsigned long long)hi);
}

static void code_watch_report(unsigned n, uint64_t a, void *uc)
{
    void *hpc = NULL;
#if defined(__aarch64__)
    const mcontext_t *mc = &((const ucontext_t *)uc)->uc_mcontext;
    hpc = (void *)(uintptr_t)mc->pc;
#else
    (void)uc;
#endif
    Dl_info dli;
    memset(&dli, 0, sizeof dli);
    int host = hpc && dladdr(hpc, &dli);
    uint64_t gva = 0;
    size_t goff = 0;
#ifdef W64_LAZY_JIT
    extern uint64_t w64_jit_lookup_host_pc(size_t host_pc, size_t *off_out);
    if (hpc) gva = w64_jit_lookup_host_pc((size_t)(uintptr_t)hpc, &goff);
#endif
    w64_log("[code-write] #%u addr %#llx by guest_fn %#llx+%#zx host %s %s last_hostfn %s", n,
            (unsigned long long)a, (unsigned long long)gva, goff,
            host && dli.dli_fname ? dli.dli_fname : "?", host && dli.dli_sname ? dli.dli_sname : "?",
            w64_current_hostfn());
#if defined(__aarch64__)
    for (int i = 0; i < 28; i += 4)
        w64_log("[code-write]   x%d %#llx %#llx %#llx %#llx", i, (unsigned long long)mc->regs[i],
                (unsigned long long)mc->regs[i + 1], (unsigned long long)mc->regs[i + 2],
                (unsigned long long)mc->regs[i + 3]);
#endif
    if (!w64_teb) return;
    CPU t = *w64_cpu();                 /* a copy: the running state must not be touched */
#ifdef W64_LAZY_JIT
    void w64_jit_sync_fault(CPU *c);
    w64_jit_sync_fault(&t);
#endif
    w64_log("[code-write]   rip %#llx rax %#llx rcx %#llx rdx %#llx r8 %#llx r9 %#llx rbx %#llx rsi %#llx rdi %#llx",
            (unsigned long long)t.rip, (unsigned long long)t.rax, (unsigned long long)t.rcx,
            (unsigned long long)t.rdx, (unsigned long long)t.r8, (unsigned long long)t.r9,
            (unsigned long long)t.rbx, (unsigned long long)t.rsi, (unsigned long long)t.rdi);
    uint64_t sp = t.rsp, top = rd64((uint64_t)(uintptr_t)w64_teb + TEB_STACK_BASE);
    for (int found = 0; found < 12 && sp + 8 <= top; sp += 8) {
        uint64_t v = rd64(sp);
        if (w64_module_by_va(v)) { w64_log("[code-write]   stack %#llx", (unsigned long long)v); found++; }
    }
}

static int code_watch_fault(siginfo_t *si, void *uc)
{
    uint64_t a = (uint64_t)(uintptr_t)si->si_addr;
    if (!g_code_page || si->si_code != SEGV_ACCERR || a < g_code_lo || a >= g_code_hi) return 0;
    if (mprotect((void *)(uintptr_t)(a & ~(g_code_page - 1)), g_code_page, PROT_READ | PROT_WRITE)) return 0;
    static unsigned count;
    unsigned n = __atomic_fetch_add(&count, 1, __ATOMIC_RELAXED);
    if (n < 64) code_watch_report(n, a, uc);
    return 1;
}

void w64_watch_game_code(void)
{
#ifdef W64_GAME_RE4
    code_watch_arm(0x140001000ull, 0x1479a9000ull);     /* .text of the logged re4.exe */
#endif
}

static void on_fault(int sig, siginfo_t *si, void *uc)
{
    if (sig == SIGSEGV && si && code_watch_fault(si, uc)) return;
    void *hpc = NULL;
    unsigned long long lr = 0, sp = 0;
#if defined(__aarch64__)
    if (uc) {
        const mcontext_t *mc = &((ucontext_t *)uc)->uc_mcontext;
        hpc = (void *)(uintptr_t)mc->pc;
        lr = (unsigned long long)mc->regs[30];
        sp = (unsigned long long)mc->sp;
    }
#elif defined(__x86_64__)
    if (uc) hpc = (void *)((ucontext_t *)uc)->uc_mcontext.gregs[REG_RIP];
#endif
    Dl_info dli;
    memset(&dli, 0, sizeof dli);
    const char *hsym = (hpc && dladdr(hpc, &dli) && dli.dli_sname) ? dli.dli_sname : "?";
    const char *hobj = (hpc && dli.dli_fname) ? dli.dli_fname : "?";
    uint64_t gva = 0;
    size_t goff = 0;
#ifdef W64_LAZY_JIT
    extern uint64_t w64_jit_lookup_host_pc(size_t host_pc, size_t *off_out);
    if (hpc) gva = w64_jit_lookup_host_pc((size_t)(uintptr_t)hpc, &goff);
#endif
    w64_log("[CRASH] signal %d addr=%p host_pc=%p (%s in %s) lr=%#llx sp=%#llx guest_fn=%#llx+%#zx last_hostfn=%s",
            sig, si ? si->si_addr : NULL, hpc, hsym, hobj, lr, sp,
            (unsigned long long)gva, goff, w64_current_hostfn());
#if defined(__aarch64__)
    if (uc && si && si->si_code > 0 && (sig == SIGSEGV || sig == SIGBUS)) {
        const mcontext_t *mc = &((ucontext_t *)uc)->uc_mcontext;
        re2_access a = re2_fault_access(mc->__reserved, sizeof mc->__reserved);
        w64_log("[fault-access] op=%s bytes=%u si_code=%d", a.access, a.bytes, si->si_code);
    }
#endif
#ifdef W64_LAZY_JIT
    { void w64_jit_sync_fault(CPU *c); if (w64_teb) w64_jit_sync_fault(w64_cpu()); }
#endif
    if (w64_teb) w64_backtrace(w64_cpu());
    if (uc) log_fault_detail(uc, hpc, gva);
    if (uc && si && (sig == SIGSEGV || sig == SIGBUS)) log_fault_context(uc, (uint64_t)(uintptr_t)si->si_addr);
    fflush(stderr);
    _exit(128 + sig);
}

void w64_shutdown(int code)
{
    w64_log("[android] exit %d", code);
    _exit(code);
}

static void env_from_property(void)
{
    char v[PROP_VALUE_MAX] = "";
    __system_property_get("debug.re2recomp.env", v);
    if (!v[0]) return;
    char *save = NULL;
    for (char *t = strtok_r(v, ";", &save); t; t = strtok_r(NULL, ";", &save)) {
        char *eq = strchr(t, '=');
        if (!eq) continue;
        *eq = 0;
        setenv(t, eq + 1, 1);
        __android_log_print(ANDROID_LOG_INFO, "RE2Recomp", "env %s=%s", t, eq + 1);
    }
}

static int g_rc = -1;
static void *game_thread(void *arg)
{
    (void)arg;
    if (w64_load(w64_gamedir)) { w64_log("[android] cannot load the game from %s", w64_gamedir); g_rc = 2; return NULL; }
    g_rc = w64_run_entry();
    w64_log("[android] game returned %d", g_rc);
    w64_shutdown(g_rc);
    return NULL;
}

static SDL_Window *g_win;
static SDL_AudioStream *g_astream;
static int g_ach = 2;
static pthread_mutex_t g_audio_mu = PTHREAD_MUTEX_INITIALIZER;

static void attach_surface(void)
{
    ANativeWindow *nw = SDL_GetPointerProperty(SDL_GetWindowProperties(g_win), SDL_PROP_WINDOW_ANDROID_WINDOW_POINTER, NULL);
    hp_wsi_set_window(nw);
    w64_log("[android] surface %p", (void *)nw);
}

#define WM_ACTIVATEAPP 0x001C

static bool SDLCALL app_lifecycle_watch(void *userdata, SDL_Event *e)
{
    (void)userdata;
    if (e->type == SDL_EVENT_WILL_ENTER_BACKGROUND) {
        if (g_astream) {
            SDL_PauseAudioStreamDevice(g_astream);
            SDL_ClearAudioStream(g_astream);
        }
        w64_user32_post_input(WM_ACTIVATEAPP, 0, 0);
        hp_wsi_pause(1, 2000);
        hp_wsi_set_window(NULL);
        if (hp_dxvk_save_pipeline_cache) hp_dxvk_save_pipeline_cache();
        w64_log("[android] paused (surface detached)");
    } else if (e->type == SDL_EVENT_DID_ENTER_FOREGROUND) {
        attach_surface();
        hp_wsi_pause(0, 0);
        if (g_astream) SDL_ResumeAudioStreamDevice(g_astream);
        w64_user32_post_input(WM_ACTIVATEAPP, 1, 0);
    }
    return true;
}

/* ---- audio: WASAPI -> single smooth SDL3 stereo float stream ---- */
static int g_dev_frames = 1024;
int w64_audio_sink_open(int rate, int channels)
{
    pthread_mutex_lock(&g_audio_mu);
    if (g_astream) {
        pthread_mutex_unlock(&g_audio_mu);
        return 0;
    }
    const char *ll_env = getenv("W64_AUDIO_LL");
    int low_latency = (ll_env && *ll_env) ? atoi(ll_env) : 1;
    SDL_SetHint(SDL_HINT_ANDROID_LOW_LATENCY_AUDIO, low_latency ? "1" : "0");
    SDL_SetHint(SDL_HINT_AUDIO_DEVICE_SAMPLE_FRAMES, low_latency ? "512" : "1024");
    SDL_AudioSpec spec = { SDL_AUDIO_F32, channels, rate };
    g_astream = SDL_OpenAudioDeviceStream(SDL_AUDIO_DEVICE_DEFAULT_PLAYBACK, &spec, NULL, NULL);
    if (!g_astream && low_latency) {
        low_latency = 0;
        SDL_SetHint(SDL_HINT_ANDROID_LOW_LATENCY_AUDIO, "0");
        SDL_SetHint(SDL_HINT_AUDIO_DEVICE_SAMPLE_FRAMES, "1024");
        g_astream = SDL_OpenAudioDeviceStream(SDL_AUDIO_DEVICE_DEFAULT_PLAYBACK, &spec, NULL, NULL);
    }
    if (!g_astream) {
        w64_log("[android] audio: %s", SDL_GetError());
        pthread_mutex_unlock(&g_audio_mu);
        return -1;
    }
    g_ach = channels;
    SDL_AudioSpec dev_spec = { 0 };
    int dev_frames = 0;
    SDL_AudioDeviceID dev_id = SDL_GetAudioStreamDevice(g_astream);
    if (dev_id && SDL_GetAudioDeviceFormat(dev_id, &dev_spec, &dev_frames) && dev_frames > 0)
        g_dev_frames = dev_frames;
    w64_log("[android] audio opened: driver=%s dev=%dHz %dch frames=%d (req=%dHz %dch) ll=%d",
            SDL_GetCurrentAudioDriver() ? SDL_GetCurrentAudioDriver() : "?",
            dev_spec.freq, dev_spec.channels, g_dev_frames, rate, channels, low_latency);
    SDL_ResumeAudioStreamDevice(g_astream);
    pthread_mutex_unlock(&g_audio_mu);
    return 0;
}
void w64_audio_sink_write(const float *frames, int n) { if (g_astream) SDL_PutAudioStreamData(g_astream, frames, n * g_ach * (int)sizeof(float)); }
int w64_audio_sink_queued(void) { return g_astream ? SDL_GetAudioStreamQueued(g_astream) / (g_ach * (int)sizeof(float)) : 0; }
int w64_audio_sink_dev_frames(void) { return g_dev_frames; }

/* ---- gamepads -> XInput pad 0 (up to 4 SDL hardware gamepads merged + on-screen PadView) ---- */
#define MAX_HW_PADS 4
typedef struct { uint16_t buttons; uint8_t lt, rt; int16_t lx, ly, rx, ry; } pad_state_t;
static SDL_Gamepad *g_pads[MAX_HW_PADS];
static pad_state_t  g_hw_pads[MAX_HW_PADS];
static pad_state_t  g_vpad;
static pthread_mutex_t g_pad_mu = PTHREAD_MUTEX_INITIALIZER;
static int g_sw, g_sh;

static int is_phantom_gamepad_name(const char *name)
{
    if (!name || !*name) return 0;
    static const char *const kBad[] = {
        "uinput-fpc", "fingerprint", "fpc", "goodix", "gpio-keys", "touchscreen",
        "synaptics", "focaltech", "atmel", "elan", "sensor", "virtual", "qwerty"
    };
    for (size_t i = 0; i < sizeof kBad / sizeof kBad[0]; i++) {
        if (strcasestr(name, kBad[i])) return 1;
    }
    return 0;
}

static int16_t pick_axis(int16_t a, int16_t b)
{
    int aa = a < 0 ? -(int)a : (int)a;
    int bb = b < 0 ? -(int)b : (int)b;
    return bb > aa ? b : a;
}

static void pad_publish(void)
{
    pthread_mutex_lock(&g_pad_mu);
    pad_state_t hw = { 0 };
    for (int i = 0; i < MAX_HW_PADS; i++) {
        if (!g_pads[i]) continue;
        hw.buttons |= g_hw_pads[i].buttons;
        if (g_hw_pads[i].lt > hw.lt) hw.lt = g_hw_pads[i].lt;
        if (g_hw_pads[i].rt > hw.rt) hw.rt = g_hw_pads[i].rt;
        hw.lx = pick_axis(hw.lx, g_hw_pads[i].lx);
        hw.ly = pick_axis(hw.ly, g_hw_pads[i].ly);
        hw.rx = pick_axis(hw.rx, g_hw_pads[i].rx);
        hw.ry = pick_axis(hw.ry, g_hw_pads[i].ry);
    }
    #define PICK(f) (g_vpad.f ? g_vpad.f : hw.f)
    w64_xinput_set(0, 1, hw.buttons | g_vpad.buttons,
                   hw.lt > g_vpad.lt ? hw.lt : g_vpad.lt,
                   hw.rt > g_vpad.rt ? hw.rt : g_vpad.rt,
                   PICK(lx), PICK(ly), PICK(rx), PICK(ry));
    #undef PICK
    pthread_mutex_unlock(&g_pad_mu);
}

static uint16_t xbutton(int b)
{
    switch (b) {
    case SDL_GAMEPAD_BUTTON_SOUTH: return 0x1000; case SDL_GAMEPAD_BUTTON_EAST: return 0x2000;
    case SDL_GAMEPAD_BUTTON_WEST: return 0x4000; case SDL_GAMEPAD_BUTTON_NORTH: return 0x8000;
    case SDL_GAMEPAD_BUTTON_BACK: return 0x20; case SDL_GAMEPAD_BUTTON_START: return 0x10;
    case SDL_GAMEPAD_BUTTON_LEFT_STICK: return 0x40; case SDL_GAMEPAD_BUTTON_RIGHT_STICK: return 0x80;
    case SDL_GAMEPAD_BUTTON_LEFT_SHOULDER: return 0x100; case SDL_GAMEPAD_BUTTON_RIGHT_SHOULDER: return 0x200;
    case SDL_GAMEPAD_BUTTON_DPAD_UP: return 0x1; case SDL_GAMEPAD_BUTTON_DPAD_DOWN: return 0x2;
    case SDL_GAMEPAD_BUTTON_DPAD_LEFT: return 0x4; case SDL_GAMEPAD_BUTTON_DPAD_RIGHT: return 0x8;
    }
    return 0;
}

static int16_t inv(int16_t v) { return v == -32768 ? 32767 : (int16_t)-v; }

static int find_pad_slot(SDL_JoystickID id)
{
    for (int i = 0; i < MAX_HW_PADS; i++)
        if (g_pads[i] && SDL_GetGamepadID(g_pads[i]) == id) return i;
    return -1;
}

static void gamepad_event(const SDL_Event *e)
{
    switch (e->type) {
    case SDL_EVENT_GAMEPAD_ADDED: {
        const char *gname = SDL_GetGamepadNameForID(e->gdevice.which);
        if (is_phantom_gamepad_name(gname)) {
            w64_log("[android] ignoring phantom OEM gamepad '%s'", gname ? gname : "?");
            return;
        }
        if (find_pad_slot(e->gdevice.which) >= 0) return;
        for (int i = 0; i < MAX_HW_PADS; i++) {
            if (!g_pads[i]) {
                SDL_Gamepad *p = SDL_OpenGamepad(e->gdevice.which);
                if (p) {
                    const char *nm = SDL_GetGamepadName(p);
                    if (is_phantom_gamepad_name(nm)) {
                        w64_log("[android] closing phantom OEM gamepad '%s'", nm ? nm : "?");
                        SDL_CloseGamepad(p);
                        return;
                    }
                    pthread_mutex_lock(&g_pad_mu);
                    g_pads[i] = p;
                    memset(&g_hw_pads[i], 0, sizeof g_hw_pads[i]);
                    pthread_mutex_unlock(&g_pad_mu);
                    w64_log("[android] gamepad[%d] '%s' opened (merged -> XInput 0)", i, nm ? nm : "?");
                }
                break;
            }
        }
        break;
    }
    case SDL_EVENT_GAMEPAD_REMOVED: {
        int s = find_pad_slot(e->gdevice.which);
        if (s >= 0) {
            pthread_mutex_lock(&g_pad_mu);
            SDL_CloseGamepad(g_pads[s]);
            g_pads[s] = NULL;
            memset(&g_hw_pads[s], 0, sizeof g_hw_pads[s]);
            pthread_mutex_unlock(&g_pad_mu);
        }
        break;
    }
    case SDL_EVENT_GAMEPAD_BUTTON_DOWN: case SDL_EVENT_GAMEPAD_BUTTON_UP: {
        int s = find_pad_slot(e->gbutton.which);
        if (s < 0) return;
        uint16_t m = xbutton(e->gbutton.button);
        pthread_mutex_lock(&g_pad_mu);
        if (e->gbutton.down) g_hw_pads[s].buttons |= m; else g_hw_pads[s].buttons &= (uint16_t)~m;
        pthread_mutex_unlock(&g_pad_mu);
        break;
    }
    case SDL_EVENT_GAMEPAD_AXIS_MOTION: {
        int s = find_pad_slot(e->gaxis.which);
        if (s < 0) return;
        int16_t v = e->gaxis.value;
        pthread_mutex_lock(&g_pad_mu);
        switch (e->gaxis.axis) {
        case SDL_GAMEPAD_AXIS_LEFTX: g_hw_pads[s].lx = v; break;
        case SDL_GAMEPAD_AXIS_LEFTY: g_hw_pads[s].ly = inv(v); break;
        case SDL_GAMEPAD_AXIS_RIGHTX: g_hw_pads[s].rx = v; break;
        case SDL_GAMEPAD_AXIS_RIGHTY: g_hw_pads[s].ry = inv(v); break;
        case SDL_GAMEPAD_AXIS_LEFT_TRIGGER: g_hw_pads[s].lt = (uint8_t)(v > 0 ? v >> 7 : 0); break;
        case SDL_GAMEPAD_AXIS_RIGHT_TRIGGER: g_hw_pads[s].rt = (uint8_t)(v > 0 ? v >> 7 : 0); break;
        }
        pthread_mutex_unlock(&g_pad_mu);
        break;
    }
    default: return;
    }
    pad_publish();
}

JNIEXPORT void JNICALL Java_ch_plum_re2recomp_Re2Activity_nativeSetPad(JNIEnv *env, jclass cls, jint buttons, jint lt, jint rt,
                                                                       jint lx, jint ly, jint rx, jint ry)
{
    (void)env; (void)cls;
    pthread_mutex_lock(&g_pad_mu);
    g_vpad.buttons = (uint16_t)buttons; g_vpad.lt = (uint8_t)lt; g_vpad.rt = (uint8_t)rt;
    g_vpad.lx = (int16_t)lx; g_vpad.ly = (int16_t)ly; g_vpad.rx = (int16_t)rx; g_vpad.ry = (int16_t)ry;
    pthread_mutex_unlock(&g_pad_mu);
    pad_publish();
}

static void *tap_thread(void *arg)
{
    uint64_t packed = (uint64_t)(uintptr_t)arg;
    int px = (int)(uint32_t)(packed & 0xFFFFFFFFu);
    int py = (int)(uint32_t)(packed >> 32);
    w64_user32_click(px, py);
    return NULL;
}

JNIEXPORT void JNICALL Java_ch_plum_re2recomp_Re2Activity_nativeTap(JNIEnv *env, jclass cls, jfloat x, jfloat y)
{
    (void)env; (void)cls;
    int px = (int)(x * (float)(g_sw > 0 ? g_sw : 1280));
    int py = (int)(y * (float)(g_sh > 0 ? g_sh : 720));
    uint64_t packed = (uint64_t)(uint32_t)px | ((uint64_t)(uint32_t)py << 32);
    pthread_t th;
    if (pthread_create(&th, NULL, tap_thread, (void *)(uintptr_t)packed) == 0) pthread_detach(th);
}

JNIEXPORT void JNICALL Java_ch_plum_re2recomp_Re2Activity_nativeLook(JNIEnv *env, jclass cls, jfloat dx, jfloat dy)
{
    (void)env; (void)cls;
    int mx = (int)(dx * (float)(g_sw > 0 ? g_sw : 1280) * 1.2f);
    int my = (int)(dy * (float)(g_sh > 0 ? g_sh : 720) * 1.2f);
    if (mx || my) w64_user32_raw_mouse(mx, my, 0, 0);
}

extern void w64_jit_stats(uint64_t *compiled_out, uint64_t *cached_out) __attribute__((weak));
extern uint64_t hp_native_present_count(void) __attribute__((weak));

JNIEXPORT jlongArray JNICALL Java_ch_plum_re2recomp_Re2Activity_nativeBootStats(JNIEnv *env, jclass cls)
{
    (void)cls;
    uint64_t comp = 0, cached = 0;
    if (w64_jit_stats) w64_jit_stats(&comp, &cached);
    uint64_t presents = hp_native_present_count ? hp_native_present_count() : 0;
    jlong vals[3] = { (jlong)comp, (jlong)cached, (jlong)presents };
    jlongArray out = (*env)->NewLongArray(env, 3);
    if (out) (*env)->SetLongArrayRegion(env, out, 0, 3, vals);
    return out;
}

/* In-game panel: run the game's clock faster to get through cutscenes. */
extern void w64_game_speed_menu(unsigned speed);
JNIEXPORT void JNICALL Java_ch_plum_re2recomp_Re2Activity_nativeSetGameSpeed(JNIEnv *env, jclass cls, jint speed)
{
    (void)env; (void)cls;
    w64_game_speed_menu((unsigned)speed);
}

extern void hp_set_fps_cap(int fps) __attribute__((weak));
extern int hp_get_fps_cap(void) __attribute__((weak));
extern int hp_present_stamps(uint64_t since, uint64_t *out, int max, uint64_t *total_out) __attribute__((weak));

/* In-game menu: change the frame-rate limit while playing (0 = no limit). */
JNIEXPORT void JNICALL Java_ch_plum_re2recomp_Re2Activity_nativeSetFpsLimit(JNIEnv *env, jclass cls, jint fps)
{
    (void)env; (void)cls;
    if (hp_set_fps_cap) hp_set_fps_cap((int)fps);
}

JNIEXPORT jint JNICALL Java_ch_plum_re2recomp_Re2Activity_nativeGetFpsLimit(JNIEnv *env, jclass cls)
{
    (void)env; (void)cls;
    return hp_get_fps_cap ? (jint)hp_get_fps_cap() : -1;
}

/* Present timestamps (CLOCK_MONOTONIC ns, same clock as System.nanoTime) for the performance HUD.
 * Returns {total presents so far, stamp of every present after `since`, oldest first}; at most 512 stamps. */
JNIEXPORT jlongArray JNICALL Java_ch_plum_re2recomp_Re2Activity_nativePresentStamps(JNIEnv *env, jclass cls, jlong since)
{
    (void)cls;
    uint64_t buf[512], total = 0;
    int n = hp_present_stamps ? hp_present_stamps((uint64_t)since, buf, 512, &total) : 0;
    jlongArray out = (*env)->NewLongArray(env, n + 1);
    if (!out) return NULL;
    jlong head = (jlong)total;
    (*env)->SetLongArrayRegion(env, out, 0, 1, &head);
    if (n > 0) (*env)->SetLongArrayRegion(env, out, 1, n, (const jlong *)buf);
    return out;
}

JNIEXPORT void JNICALL Java_ch_plum_re2recomp_Re2Activity_nativeKey(JNIEnv *env, jclass cls, jint vk, jboolean down)
{
    (void)env; (void)cls;
    if (vk) w64_user32_key((int)vk, down ? 1 : 0);
}

static int vk_from_scancode(int sc)
{
    if (sc >= 4 && sc <= 29) return 'A' + (sc - 4);
    if (sc >= 30 && sc <= 38) return '1' + (sc - 30);
    if (sc == 39) return '0';
    if (sc >= 58 && sc <= 69) return 0x70 + (sc - 58);
    switch (sc) {
    case 40: return 0x0D; case 41: return 0x1B; case 42: return 0x08; case 43: return 0x09; case 44: return 0x20;
    case 45: return 0xBD; case 46: return 0xBB; case 47: return 0xDB; case 48: return 0xDD; case 49: return 0xDC;
    case 51: return 0xBA; case 52: return 0xDE; case 53: return 0xC0; case 54: return 0xBC; case 55: return 0xBE;
    case 56: return 0xBF; case 57: return 0x14;
    case 73: return 0x2D; case 74: return 0x24; case 75: return 0x21; case 76: return 0x2E; case 77: return 0x23;
    case 78: return 0x22; case 79: return 0x27; case 80: return 0x25; case 81: return 0x28; case 82: return 0x26;
    case 224: case 228: return 0x11;
    case 225: case 229: return 0x10;
    case 226: case 230: return 0x12;
    }
    return 0;
}

static void key(const SDL_KeyboardEvent *k)
{
    int vk = vk_from_scancode(k->scancode);
    if (vk) w64_user32_key(vk, k->type == SDL_EVENT_KEY_DOWN);
}

static void mkdirs(const char *path)
{
    char buf[1400];
    snprintf(buf, sizeof buf, "%s", path);
    for (char *p = buf + 1; *p; p++) {
        if (*p == '/') { *p = '\0'; mkdir(buf, 0777); *p = '/'; }
    }
    mkdir(buf, 0777);
}

#if defined(W64_GAME_RE4)
/* RE4 reads local_config.ini (DirectX 12) from game_overlay/, which hides the PC file (left untouched).
 * The output is always 1920x1080 (the game lays out nothing else), so the launcher's resolution is
 * applied as the game's internal "Image Quality", and the launcher's preset as its graphics options.
 * Key names and value ranges come from PC users' local_config.ini files. Rewritten only when a launcher
 * setting changes, to keep choices made in the game. */
static void seed_re4_config(const char *userdir, int sw, int sh, const char *preset, const char *res)
{
    char dir[1400], p[1500], mp[1500], want[64], have[64] = "";
    snprintf(dir, sizeof dir, "%s/game_overlay", userdir);
    mkdirs(dir);
    snprintf(p, sizeof p, "%s/" GAME_CONFIG, dir);
    snprintf(mp, sizeof mp, "%s/.cfg_re4_v2", userdir);
    /* what the game left in the file last time: shows which values it kept */
    FILE *old = fopen(p, "rb");
    if (old) {
        char line[160];
        for (int n = 0; n < 80 && fgets(line, sizeof line, old); n++) {
            line[strcspn(line, "\r\n")] = 0;
            if (line[0]) w64_log("[re4cfg] %s", line);
        }
        fclose(old);
    }
    if (!res || !*res) res = "720";
    int quality = !strcmp(res, "540") ? 0 : !strcmp(res, "720") ? 1 : !strcmp(res, "900") ? 3 : 5;
    int low = !strcmp(preset, "low"), high = !strcmp(preset, "high");
#define PICK(l, b, h) (low ? (l) : high ? (h) : (b))
    snprintf(want, sizeof want, "%s:%s:%dx%d", preset, res, sw, sh);
    FILE *f = fopen(mp, "rb");
    if (f) { size_t n = fread(have, 1, sizeof have - 1, f); have[n] = 0; fclose(f); }
    if (access(p, F_OK) == 0 && !strcmp(have, want)) return;
    f = fopen(p, "wb");
    if (!f) { w64_log("[android] cannot write " GAME_CONFIG); return; }
    fprintf(f, "[Render]\r\nCapability=DirectX12\r\n"
               "[RenderConfig]\r\nNormalWindowResolution=(%d.000000,%d.000000)\r\n"
               "FullScreenMode=false\r\nWindowMode=Normal\r\n", sw, sh);
    fprintf(f, "[AppRender]\r\nAppVsync=0\r\nAppImageQuality=%d\r\n"
               "AppUpScalingTypeFSR1=0\r\nAppUpScalingTypeFSR2=0\r\n", quality);
    fprintf(f, "AppShadowQuality=%d\r\nAppShadowCache=1\r\nAppContactShadow=%d\r\n"
               "AppVolumeLightQuality=%d\r\nAppBloom=%d\r\nAppSSRefrection=%d\r\nAppSSSSSetting=%d\r\n",
            PICK(0, 1, 3), PICK(0, 0, 1), PICK(0, 1, 3), PICK(0, 1, 1), PICK(0, 0, 1), PICK(0, 1, 1));
    fprintf(f, "AppAmbientOcclusion=%d\r\nAppParticleLighting=%d\r\nAppLensFrare=%d\r\n"
               "AppTextureQuality=%d\r\nAppTextureFilterQuality=%d\r\nAppMeshQuality=%d\r\n",
            PICK(0, 1, 2), PICK(0, 0, 1), PICK(0, 1, 1), PICK(2, 4, 6), PICK(1, 3, 4), PICK(0, 2, 3));
    fprintf(f, "AppAntiAliasQuality=%d\r\nAppLensDistorsion=0\r\nAppDepthOfField=%d\r\n"
               "AppMotionBlur=0\r\nAppStrandHair=0\r\nAppTessellation=%d\r\n",
            PICK(4, 2, 2), PICK(0, 0, 1), PICK(0, 0, 1));
#undef PICK
    fclose(f);
    f = fopen(mp, "wb");
    if (f) { fputs(want, f); fclose(f); }
    w64_log("[android] new " GAME_CONFIG ": preset %s, resolution %s -> AppImageQuality=%d", preset, res, quality);
}
#endif

#if defined(W64_GAME_RE8)
/* RE8 reads config.ini from game_overlay/, which hides the PC file (left untouched). Output follows
 * a fixed 1920x1080 window; the launcher's resolution sets the internal ImageQualityRate. Key names come from PC
 * users' config.ini files. TextureQuality is a hashed value and is left to the game. Rewritten only
 * when a launcher setting changes, to keep choices made in the game. */
static void seed_re8_config(const char *userdir, int sw, int sh, const char *preset, const char *res)
{
    char dir[1400], p[1500], mp[1500], want[64], have[64] = "";
    snprintf(dir, sizeof dir, "%s/game_overlay", userdir);
    mkdirs(dir);
    snprintf(p, sizeof p, "%s/" GAME_CONFIG, dir);
    snprintf(mp, sizeof mp, "%s/.cfg_re8_v4", userdir);
    if (!res || !*res) res = "720";
    const char *rate = !strcmp(res, "540") || !strcmp(res, "720") ? "0.5" : !strcmp(res, "900") ? "0.67" : "0.83";
    int low = !strcmp(preset, "low"), high = !strcmp(preset, "high");
#define PICK(l, b, h) (low ? (l) : high ? (h) : (b))
    snprintf(want, sizeof want, "%s:%s:%dx%d", preset, res, sw, sh);
    FILE *f = fopen(mp, "rb");
    if (f) { size_t n = fread(have, 1, sizeof have - 1, f); have[n] = 0; fclose(f); }
    if (access(p, F_OK) == 0 && !strcmp(have, want)) return;
    f = fopen(p, "wb");
    if (!f) { w64_log("[android] cannot write " GAME_CONFIG); return; }
    fprintf(f, "[Render]\r\nCapability=DirectX12\r\nTargetPlatform=DirectX12\r\n"
               "[AppRenderConfig]\r\nHDRMode=false\r\nFPS=VARIABLE\r\nRayTracing=false\r\nFilmGrain=false\r\n"
               "[RenderConfig]\r\nNormalWindowResolution=(%d.000000,%d.000000)\r\n"
               "WindowMode=Normal\r\nFullScreenMode=false\r\nVSync=false\r\n"
               "ImageQualityRate=%s\r\nAntiAliasing=TAA\r\nVRSSetting=Off\r\n", sw, sh, rate);
    fprintf(f, "MeshQuality=%s\r\nShadowQuality=%s\r\nSamplerQuality=%s\r\nContactShadowSetting=%s\r\n",
            PICK("STANDARD", "STANDARD", "HIGH"), PICK("STANDARD", "STANDARD", "HIGH"),
            PICK("Trilinear", "Anisotropic16", "Anisotropic16"), PICK("OFF", "OFF", "ON"));
    fprintf(f, "AOSetting=%s\r\nSSRSetting=%s\r\nSSSSSetting=%s\r\nShadowCacheEnable=true\r\n"
               "BloomEnable=%s\r\nLensFlareEnable=%s\r\nDepthOfFiledEnable=%s\r\nLensDistortionSetting=OFF\r\n",
            PICK("LOWEST", "LOWEST", "HIGH"), PICK("false", "false", "true"), PICK("OFF", "ON", "ON"),
            PICK("false", "true", "true"), PICK("false", "true", "true"), PICK("false", "false", "true"));
#undef PICK
    fclose(f);
    f = fopen(mp, "wb");
    if (f) { fputs(want, f); fclose(f); }
    w64_log("[android] new " GAME_CONFIG ": preset %s, resolution %s -> %dx%d", preset, res, sw, sh);
}
#endif

/* Seed re2_config.ini into <userdir>/game_overlay/ on first run or whenever the user
 * switches Resolution, Graphics Preset, or FPS cap in the launcher (original PC folder stays RO).
 * Uses exact RE Engine DX11 INI keys & inverted boolean indices (0 = On, 1 = Off) verified on device. */
static void seed_re2_config(const char *userdir, int sw, int sh, int fps_cap, const char *preset)
{
    char dir[1400], p[1500], mp[1500];
    snprintf(dir, sizeof dir, "%s/game_overlay", userdir);
    mkdirs(dir);
    snprintf(p, sizeof p, "%s/" GAME_CONFIG, dir);
    snprintf(mp, sizeof mp, "%s/.cfg_re2_v8", userdir);
    long pages = sysconf(_SC_PHYS_PAGES), ps = sysconf(_SC_PAGESIZE);
    uint64_t ram = (pages > 0 && ps > 0) ? (uint64_t)pages * (uint64_t)ps : (8ull << 30);
    const char *panvk_env = getenv("RE2_PANVK");
    int is_panvk = (panvk_env && panvk_env[0] == '1');
    int low_ram = (ram <= (9ull << 30)) || is_panvk;
    int is_low = (preset && strcmp(preset, "low") == 0);
    int is_high = (preset && strcmp(preset, "high") == 0);
    const char *il_env = getenv("HP_RE2_INTERLACED");
    /* Use RE Engine native temporal Interlaced rendering by default on Low, and on <=8 GB / 30 FPS
     * mobile thermal profiles at Balanced/900p+ (cuts G-buffer & deferred lighting ~42% while TAA
     * reconstructs a crisp frame; >=12 GB flagships like Odin 3 stay full Progressive). */
    int auto_il = is_low || is_panvk || (low_ram && (fps_cap == 30 || sw >= 1600));
    int rmethod = (il_env && *il_env) ? (atoi(il_env) != 0 ? 1 : 0) : (auto_il ? 1 : 0);
    const char *fsr_env = getenv("HP_RE2_FSR");
    int fsr_ovr = (fsr_env && *fsr_env) ? atoi(fsr_env) : -1;
    char want_sig[128], have_sig[128] = "";
    snprintf(want_sig, sizeof want_sig, "%s:%d:%dx%d:r%d:p%d:m%d:f%d\n",
             preset ? preset : "balanced", fps_cap, sw, sh, low_ram, is_panvk, rmethod, fsr_ovr);
    FILE *mf = fopen(mp, "rb");
    if (mf) {
        size_t n = fread(have_sig, 1, sizeof have_sig - 1, mf);
        have_sig[n] = 0;
        fclose(mf);
    }
    if (access(p, F_OK) == 0 && strcmp(have_sig, want_sig) == 0) return;

    int res_idx = 0;
    for (int i = 0, mw = 0, mh = 0; w64_user32_mode(i, &mw, &mh); i++) {
        if (mw == sw && mh == sh) res_idx = i;
    }

    /* Default: Balanced.
     * - >=12 GB flagships (e.g. Odin 3 / Adreno 830): full Progressive, 3 GB tex, 8x AF, High mesh/shadows,
     *   HBAO+, Mid Volumetrics, SSR, SSSS, Contact Shadows, FXAA+TAA, FSR Ultra Quality.
     * - <=8 GB devices (e.g. Tab S8 Ultra / Adreno 730): mobile thermal Balanced — High 1 GB tex, 8x AF,
     *   Mid mesh, 512px Shadows + Shadow Cache, SSAO, Low Volumetrics, Bloom, TAA, Lens Distortion off
     *   (sharper + faster), Interlaced + resolution-scaled FSR (UQ @ <=720p, Quality @ 900p, Balanced @ 1080p+)
     *   for sustained locked 30 fps even at 900p/1080p under Snapdragon 8 Gen 1 thermal equilibrium. */
    int tex = 5, samp = 4, mesh = 2, aa = 3, shd = 3, ao = 2, flare = 0;
    int vol = 1, refl = 0, ssss = 0, dof = 1, lens = 2, cshd = 0, part = 0, fsr = 1;
    if (is_low) {
        /* 0.25 GB textures on <=8 GB devices (avoids RPD LMK kills), 1 GB on >=12 GB + 2x AF + FSR. */
        tex = low_ram ? 1 : 3; samp = 2; mesh = 1; aa = 1; shd = 1; ao = 0; flare = 1;
        vol = 0; refl = 1; ssss = 1; dof = 1; lens = 0; cshd = 1; part = 1;
        fsr = (low_ram && sw >= 1920) ? 3 : 2;
    } else if (is_high) {
        /* High PC fidelity: 4 GB textures (2 GB on <=8 GB RAM), 16x AF, HBAO+, SSR, Volumetrics. */
        tex = low_ram ? 4 : 6; samp = 5; mesh = low_ram ? 2 : 3; aa = 3;
        shd = low_ram ? 2 : 4; ao = 2; flare = 0; vol = low_ram ? 1 : 2;
        refl = 0; ssss = 0; dof = 0; lens = 2; cshd = 0; part = 0;
        fsr = (low_ram && sw >= 1920) ? 1 : 0;
    } else if (low_ram) {
        tex = 3; samp = 4; mesh = 1; aa = 2; shd = 1; ao = 1; flare = 1;
        vol = 0; refl = 1; ssss = 1; dof = 1; lens = 0; cshd = 1; part = 1;
        fsr = (sw >= 1920) ? 3 : (sw >= 1500) ? 2 : 1;
    }
    if (is_panvk && tex > 2) tex = 2; /* PanVK: cap texture pool at 0.5 GB to avoid ~2.7 GB VRAM OOM */
    if (fsr_ovr >= 0 && fsr_ovr <= 4) fsr = fsr_ovr;
    /* Always use PCFrame_Rate=2 (Variable) in RE2 so the precision monotonic pacer in
     * hp_native_present() is the single source of truth for 30/60 FPS pacing (avoids double-limiting
     * with RE2's FIXING30 sleeper and prevents 150-300 fps menu thermal spikes on 120 Hz MAILBOX). */
    int fr = 2;
    FILE *f = fopen(p, "wb");
    if (!f) return;
    fprintf(f,
        "[Render]\r\n"
        "Capability=DirectX11\r\n"
        "TargetPlatform=DirectX11\r\n"
        "MainMenu=True\r\n"
        "LastCrashReport=\r\n"
        "[RenderConfig]\r\n"
        "RenderConfigEnable=True\r\n"
        "NormalWindowResolution=%d,%d\r\n"
        "FullScreenMode=False\r\n"
        "WindowMode=Borderless\r\n"
        "VSync=False\r\n"
        "FramerateSetting=%s\r\n"
        "PCDXver=DirectX11\r\n"
        "PCColorSpace=0\r\n"
        "PCWindowMode=2\r\n"
        "PCResolution=%d\r\n"
        "PCRefreshRate=0\r\n"
        "PCFrame_Rate=%d\r\n"
        "PCVSync=1\r\n"
        "PCRenderingMethod=%d\r\n"
        "PCImage_Quality=5\r\n"
        "PCTextureQuality=%d\r\n"
        "PCSamplerQuality=%d\r\n"
        "PCMeshQuality=%d\r\n"
        "PCAntiAliasing=%d\r\n"
        "PCMotionBlurEnable=1\r\n"
        "PCShadowQuality=%d\r\n"
        "PCShadowCacheEnable=0\r\n"
        "PCAOSetting=%d\r\n"
        "PCBloomEnable=0\r\n"
        "PCLensFlareEnable=%d\r\n"
        "PCVolumeLight=%d\r\n"
        "PCReflection=%d\r\n"
        "PCSSSS=%d\r\n"
        "PCDOF=%d\r\n"
        "PCLensDistortion=%d\r\n"
        "PCFilmGrainNoise=1\r\n"
        "PCContactShadow=%d\r\n"
        "PCParticleLight=%d\r\n"
        "PCGIReflection=0\r\n"
        "PCRaytracingReflection=0\r\n"
        "PCFidelityFXResolution=%d\r\n"
        "PCRaytracingAO=0\r\n"
        "[Display]\r\n"
        "HDRmode=0\r\n",
        sw, sh, "VARIABLE",
        res_idx, fr, rmethod, tex, samp, mesh, aa, shd, ao, flare, vol, refl, ssss, dof, lens, cshd, part, fsr);
    fclose(f);
    mf = fopen(mp, "wb");
    if (mf) { fputs(want_sig, mf); fclose(mf); }
    w64_log("[android] wrote " GAME_CONFIG " (DX11 Borderless %dx%d, preset=%s, %d fps, rmethod=%d, fsr=%d, tex=%d, low_ram=%d)",
            sw, sh, preset ? preset : "balanced", fps_cap, rmethod, fsr, tex, low_ram);
}

__attribute__((visibility("default"))) int SDL_main(int argc, char *argv[])
{
    env_from_property();
    snprintf(w64_gamedir, sizeof w64_gamedir, "%s", argc > 1 ? argv[1] : "/sdcard/Android/data/com.recomp.native/files/game");
    snprintf(w64_userdir, sizeof w64_userdir, "%s", argc > 2 ? argv[2] : "/sdcard/Android/data/com.recomp.native/files/user");
    mkdir(w64_userdir, 0777);
    setenv("DXVK_STATE_CACHE_PATH", w64_userdir, 0);
    setenv("DXVK_LOG_PATH", w64_userdir, 0);
    {
        const char *mcache_env = getenv("RE2_MESA_CACHE_DIR");
        char mcache[1200];
        if (mcache_env && *mcache_env)
            snprintf(mcache, sizeof mcache, "%s", mcache_env);
        else
            snprintf(mcache, sizeof mcache, "%s/mesa_cache", w64_userdir);
        mkdirs(mcache);
        setenv("MESA_SHADER_CACHE_DIR", mcache, 0);
        setenv("XDG_CACHE_HOME", mcache, 0);
    }
    /* Avoid unnecessary mid-frame render-pass splits on tile-based mobile GPUs (Adreno/Mali). */
    setenv("HP_DXVK_IMPLICIT_FLUSH", "0", 0);
    {
        char errp[1200];
        snprintf(errp, sizeof errp, "%s/stderr.log", w64_userdir);
        if (freopen(errp, "w", stderr)) setvbuf(stderr, NULL, _IOLBF, 0);
    }
    {
        static uint8_t altstack[1 << 16];
        stack_t ss = { .ss_sp = altstack, .ss_size = sizeof altstack };
        sigaltstack(&ss, NULL);
        struct sigaction sa;
        memset(&sa, 0, sizeof sa);
        sa.sa_sigaction = on_fault;
        sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
        sigaction(SIGSEGV, &sa, NULL);
        sigaction(SIGBUS, &sa, NULL);
        sigaction(SIGILL, &sa, NULL);
        sigaction(SIGFPE, &sa, NULL);
        sigaction(SIGABRT, &sa, NULL);
    }
    char logp[1200];
    snprintf(logp, sizeof logp, "%s/runtime.log", w64_userdir);
    unlink(logp);
    setenv("W64_LOGFILE", logp, 0);
    if (getenv("W64_TRACE")) w64_trace = atoi(getenv("W64_TRACE"));
    { extern int g_eh_trace; if (getenv("W64_EH_TRACE")) g_eh_trace = 1; }
    if (chdir(w64_gamedir)) {}

    /* Load selected Vulkan driver (Auto Adreno-6xx Turnip / System / Custom user .zip/.so) BEFORE DXVK init. */
    const char *vk_tmp = getenv("RE2_VK_TEMP_DIR");
    re2LoadCustomVulkanDriver(vk_tmp ? vk_tmp : w64_userdir);
    int is_panvk = (re2GetVulkanDriverSummary() && strcasestr(re2GetVulkanDriverSummary(), "panvk"))
                || (re2GetDetectedGpu() && strcasestr(re2GetDetectedGpu(), "panvk"));
    if (is_panvk) {
        setenv("RE2_PANVK", "1", 1);
        w64_log("[diag] PanVK detected: capping VRAM budget to 1536 MiB, low-RAM textures & 32 MiB DXVK chunks");
    }

    if (!getenv("DXVK_CONFIG_FILE")) {
        const char *fe0 = getenv("W64_FPS_CAP");
        int fcap0 = (fe0 && atoi(fe0) == 30) ? 30 : 60;
        long pages0 = sysconf(_SC_PHYS_PAGES), ps0 = sysconf(_SC_PAGESIZE);
        uint64_t ram0 = (pages0 > 0 && ps0 > 0) ? (uint64_t)pages0 * (uint64_t)ps0 : (8ull << 30);
        int low_ram0 = (ram0 <= (9ull << 30));
        char confp[1200];
        snprintf(confp, sizeof confp, "%s/dxvk.conf", w64_userdir);
        FILE *cf = fopen(confp, "w");
        if (cf) {
            fprintf(cf,
                "d3d11.disableMsaa = True\n"
                "d3d11.relaxedBarriers = True\n"
                "d3d11.floatControls = False\n"
                "dxvk.numCompilerThreads = %d\n"
                "dxgi.maxFrameLatency = %d\n",
                getenv("HP_SHADER_THREADS") ? atoi(getenv("HP_SHADER_THREADS")) : (is_panvk || fcap0 <= 30) ? 2 : getenv("W64_PERF") ? 4 : 3,
                getenv("HP_FRAME_QUEUE") ? atoi(getenv("HP_FRAME_QUEUE")) : (is_panvk || fcap0 <= 30) ? 2 : 3);
            if (is_panvk) {
                fprintf(cf,
                    "dxvk.maxChunkSize = 32\n"
                    "dxgi.maxDeviceMemory = 1536\n");
            } else if (low_ram0) {
                /* <=8 GB devices (e.g. One UI + RADV): 32 MiB DXVK allocator slabs & 2048 MiB
                 * DXGI VRAM cap reduce fragmentation spikes and prevent Android LMK kills in RPD. */
                fprintf(cf,
                    "dxvk.maxChunkSize = 32\n"
                    "dxgi.maxDeviceMemory = 2048\n");
            }
            fclose(cf);
            setenv("DXVK_CONFIG_FILE", confp, 0);
        }
    }

    SDL_SetHint(SDL_HINT_ORIENTATIONS, "LandscapeLeft LandscapeRight");
    if (!SDL_Init(SDL_INIT_VIDEO | SDL_INIT_EVENTS | SDL_INIT_AUDIO | SDL_INIT_GAMEPAD)) { w64_log("[android] SDL_Init: %s", SDL_GetError()); return 1; }
    g_win = SDL_CreateWindow(GAME_TITLE, 0, 0, SDL_WINDOW_FULLSCREEN);
    if (!g_win) { w64_log("[android] SDL_CreateWindow: %s", SDL_GetError()); return 1; }
    SDL_GetWindowSizeInPixels(g_win, &g_sw, &g_sh);
    const char *rs = getenv("W64_RENDER_SIZE");
    if (rs) sscanf(rs, "%dx%d", &g_sw, &g_sh);
    if (g_sw < g_sh) { int t = g_sw; g_sw = g_sh; g_sh = t; }
#if defined(W64_RE_D3D12)
    {   /* Memory is shared with Android: a 16 GB "VRAM" budget lets texture streaming crowd out everything else */
        const char *pr = getenv("W64_GFX_PRESET");
#if defined(W64_GAME_RE8)
        /* RE8 automatic budget stays at 4 GB; a larger one chosen in the launcher (up to 16) is kept */
        (void)pr;
        setenv("HP_VRAM_GB", "4", 0);
#else
        setenv("HP_VRAM_GB", pr && !strcmp(pr, "low") ? "4" : pr && !strcmp(pr, "high") ? "8" : "6", 0);
#endif
    }
#if defined(W64_GAME_RE4) || defined(W64_GAME_RE8)
    g_sw = 1920; g_sh = 1080;   /* RE4 lays out 1920x1080; a smaller surface showed only its top left part */
#endif
#endif
    const char *fps_env = getenv("W64_FPS_CAP");
    int fps_cap = (fps_env && atoi(fps_env) == 30) ? 30 : 60;
    const char *preset = getenv("W64_GFX_PRESET");
    if (!preset || !*preset) preset = "balanced";
    int real_cap = fps_env ? atoi(fps_env) : 0;   /* 0 = no limit */
    w64_user32_set_screen(g_sw, g_sh);
    hp_wsi_set_screen((uint32_t)g_sw, (uint32_t)g_sh);
    char scr[32];
    snprintf(scr, sizeof scr, "%dx%d", g_sw, g_sh);
    setenv("W64_SCREEN", scr, 1);
#if defined(W64_GAME_RE8)
    /* phones share one RAM: a larger "VRAM" budget left this game under 1 GB free */
    const char *vram = getenv("HP_VRAM_GB");
    if (!vram || atoi(vram) <= 0) setenv("HP_VRAM_GB", "4", 1);
    else if (atoi(vram) > 16) setenv("HP_VRAM_GB", "16", 1);
    seed_re8_config(w64_userdir, g_sw, g_sh, preset, getenv("W64_RES_MODE"));
    (void)seed_re2_config;
#elif defined(W64_GAME_RE4)
    seed_re4_config(w64_userdir, g_sw, g_sh, preset, getenv("W64_RES_MODE"));   /* the RE2 keys below mean nothing to RE4 */
    (void)seed_re2_config;
#else
    seed_re2_config(w64_userdir, g_sw, g_sh, fps_cap, preset);
#endif

    /* Self-describing startup diagnostic header (also persisted for 1-Tap Copy Log). */
    w64_log("[diag] GPU: %s", re2GetDetectedGpu());
    w64_log("[diag] TU_DEBUG=%s | VRAM GB=%s", getenv("TU_DEBUG") ? getenv("TU_DEBUG") : "(unset)",
            getenv("HP_VRAM_GB") ? getenv("HP_VRAM_GB") : "(auto)");
    w64_log("[diag] %s", re2GetVulkanDriverSummary());
    w64_log("[diag] Render: %dx%d | Preset: %s | FPS cap: %d | JIT: re2jit-v4", g_sw, g_sh, preset, real_cap);
    w64_log("[diag] Game: %s | User: %s | Saves: %s", w64_gamedir, w64_userdir,
            getenv("W64_SAVEDIR") ? getenv("W64_SAVEDIR") : "(default)");
    {
        char diagp[1200];
        snprintf(diagp, sizeof diagp, "%s/last_diag.txt", w64_userdir);
        FILE *df = fopen(diagp, "w");
        if (df) {
            fprintf(df, "GPU: %s\n%s\nRender: %dx%d | Preset: %s | FPS: %d | JIT: re2jit-v4\n",
                    re2GetDetectedGpu(), re2GetVulkanDriverSummary(), g_sw, g_sh, preset, real_cap);
            fclose(df);
        }
    }
    attach_surface();
    SDL_AddEventWatch(app_lifecycle_watch, NULL);
    pad_publish();

    pthread_attr_t at;
    pthread_attr_init(&at);
    pthread_attr_setstacksize(&at, 64u << 20);
    pthread_t th;
    if (pthread_create(&th, &at, game_thread, NULL)) { w64_log("[android] pthread_create failed"); return 1; }

    for (;;) {
        SDL_Event e;
        if (!SDL_WaitEvent(&e)) break;
        switch (e.type) {
        case SDL_EVENT_KEY_DOWN: case SDL_EVENT_KEY_UP:
            key(&e.key);
            break;
        case SDL_EVENT_GAMEPAD_ADDED: case SDL_EVENT_GAMEPAD_REMOVED: case SDL_EVENT_GAMEPAD_BUTTON_DOWN:
        case SDL_EVENT_GAMEPAD_BUTTON_UP: case SDL_EVENT_GAMEPAD_AXIS_MOTION:
            gamepad_event(&e);
            break;
        case SDL_EVENT_WINDOW_RESTORED:
        case SDL_EVENT_WINDOW_SHOWN:
        case SDL_EVENT_WINDOW_EXPOSED:
            if (!hp_wsi_has_window()) {
                attach_surface();
                if (hp_wsi_has_window()) {
                    hp_wsi_pause(0, 0);
                    w64_user32_post_input(WM_ACTIVATEAPP, 1, 0);
                }
            }
            break;
        case SDL_EVENT_TERMINATING:
        case SDL_EVENT_QUIT:
            w64_shutdown(0);
            break;
        default:
            break;
        }
    }
    return 0;
}

/* Cheats (jit/src/cheats.rs). The AOT-only build has no JIT library, so it reports "unavailable". */
JNIEXPORT void JNICALL Java_ch_plum_re2recomp_Re2Activity_nativeSetCheats(JNIEnv *env, jclass cls, jint flags)
{
    (void)env; (void)cls; (void)flags;
#ifdef W64_LAZY_JIT
    extern void w64_cheat_set(uint32_t flags);
    w64_cheat_set((uint32_t)flags);
#endif
}

JNIEXPORT jint JNICALL Java_ch_plum_re2recomp_Re2Activity_nativeCheatStatus(JNIEnv *env, jclass cls, jint index)
{
    (void)env; (void)cls; (void)index;
#ifdef W64_LAZY_JIT
    extern int32_t w64_cheat_status(uint32_t index);
    return w64_cheat_status((uint32_t)index);
#else
    return -1;
#endif
}
