#include <jni.h>

#include <android/log.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <linux/uinput.h>
#include <poll.h>
#include <sys/eventfd.h>
#include <sys/inotify.h>
#include <sys/ioctl.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <sstream>
#include <string>

namespace {

constexpr const char *kLogTag = "JoyCon2Uinput";
constexpr int kNintendoVendor = 0x057e;
constexpr int kJoyConLeftProduct = 0x2006;
constexpr int kJoyConRightProduct = 0x2007;
constexpr int kJoyCon2LeftProduct = 0x2067;
constexpr int kJoyCon2RightProduct = 0x2066;
constexpr int kMaxRumbleEffects = 16;
constexpr int32_t kStickMax = 32767;
constexpr size_t kDrainBatchSize = 64;

constexpr std::array<int, 15> kVirtualButtonCodes = {
        BTN_SOUTH, BTN_EAST, BTN_C, BTN_NORTH, BTN_WEST, BTN_Z,
        BTN_TL, BTN_TR, BTN_TL2, BTN_TR2, BTN_SELECT, BTN_START,
        BTN_MODE, BTN_THUMBL, BTN_THUMBR
};

std::mutex gErrorMutex;
std::string gLastError;

void setLastError(const std::string &message) {
    std::lock_guard<std::mutex> guard(gErrorMutex);
    gLastError = message;
    if (!message.empty()) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "%s", message.c_str());
    }
}

std::string lastError() {
    std::lock_guard<std::mutex> guard(gErrorMutex);
    return gLastError;
}

std::string errnoMessage(const std::string &prefix) {
    return prefix + ": " + std::strerror(errno) + " (" + std::to_string(errno) + ")";
}

jstring toJavaString(JNIEnv *env, const std::string &value) {
    return env->NewStringUTF(value.c_str());
}

void signalEventFd(int fd) {
    if (fd < 0) {
        return;
    }
    const uint64_t one = 1;
    const ssize_t ignored = write(fd, &one, sizeof(one));
    (void) ignored;
}

void drainEventFd(int fd) {
    if (fd < 0) {
        return;
    }
    uint64_t value = 0;
    while (read(fd, &value, sizeof(value)) > 0) {
    }
}

void drainInotifyFd(int fd) {
    if (fd < 0) {
        return;
    }
    alignas(inotify_event) char buffer[1024];
    while (read(fd, buffer, sizeof(buffer)) > 0) {
    }
}

bool hasBit(const unsigned long *bits, int bit) {
    const size_t bitsPerLong = sizeof(unsigned long) * 8U;
    return (bits[bit / bitsPerLong] & (1UL << (bit % bitsPerLong))) != 0UL;
}

bool isJoyConGameInputNode(int fd, input_id &id) {
    if (ioctl(fd, EVIOCGID, &id) < 0) {
        return false;
    }
    const bool isLeft = id.product == kJoyConLeftProduct || id.product == kJoyCon2LeftProduct;
    const bool isRight = id.product == kJoyConRightProduct || id.product == kJoyCon2RightProduct;
    if (id.vendor != kNintendoVendor || (!isLeft && !isRight)) {
        return false;
    }
    char nameBuf[128] = {};
    if (ioctl(fd, EVIOCGNAME(sizeof(nameBuf) - 1), nameBuf) >= 0) {
        if (std::strstr(nameBuf, "IMU") != nullptr) {
            return false;
        }
    }
    unsigned long evBits[(EV_MAX / (sizeof(unsigned long) * 8U)) + 1U] = {};
    if (ioctl(fd, EVIOCGBIT(0, sizeof(evBits)), evBits) < 0) {
        return false;
    }
    return hasBit(evBits, EV_KEY) && hasBit(evBits, EV_ABS);
}

struct VirtualState {
    uint32_t buttons = 0;
    int32_t hatX = 0;
    int32_t hatY = 0;
    int32_t lx = 0;
    int32_t ly = 0;
    int32_t rx = 0;
    int32_t ry = 0;
    int32_t brake = 0;
    int32_t gas = 0;

    bool operator==(const VirtualState &other) const {
        return buttons == other.buttons
                && hatX == other.hatX
                && hatY == other.hatY
                && lx == other.lx
                && ly == other.ly
                && rx == other.rx
                && ry == other.ry
                && brake == other.brake
                && gas == other.gas;
    }
};

struct VirtualGamepad {
    int fd = -1;
    int wakeFd = -1;
    bool created = false;
    std::atomic<bool> stopRumble{false};
    std::mutex writeMutex;
    VirtualState lastState{};
    bool hasWrittenState = false;
    std::array<ff_effect, kMaxRumbleEffects> effects{};
    std::array<bool, kMaxRumbleEffects> effectValid{};
};

struct GrabSlot {
    int fd = -1;
    std::string path;
    int product = 0;
};

struct ClassicHidSilencer {
    std::array<GrabSlot, 2> slots;
    int wakeFd = -1;
    int inotifyFd = -1;
    std::atomic<bool> stopRequested{false};
    std::atomic<bool> anyGrabbed{false};

    ~ClassicHidSilencer() {
        for (GrabSlot &slot : slots) {
            if (slot.fd >= 0) {
                ioctl(slot.fd, EVIOCGRAB, 0);
                close(slot.fd);
                slot.fd = -1;
            }
        }
        if (inotifyFd >= 0) {
            close(inotifyFd);
            inotifyFd = -1;
        }
        if (wakeFd >= 0) {
            close(wakeFd);
            wakeFd = -1;
        }
    }
};

VirtualGamepad *fromVirtualHandle(jlong value) {
    return reinterpret_cast<VirtualGamepad *>(static_cast<intptr_t>(value));
}

ClassicHidSilencer *fromSilencerHandle(jlong value) {
    return reinterpret_cast<ClassicHidSilencer *>(static_cast<intptr_t>(value));
}

bool setCapability(int fd, unsigned long request, int code, const char *label) {
    if (ioctl(fd, request, code) >= 0) {
        return true;
    }
    setLastError(errnoMessage(std::string("uinput ") + label));
    return false;
}

bool setAbsoluteAxis(int fd, int code, int minimum, int maximum, int flat) {
    uinput_abs_setup setup{};
    setup.code = static_cast<__u16>(code);
    setup.absinfo.minimum = minimum;
    setup.absinfo.maximum = maximum;
    setup.absinfo.flat = flat;
    setup.absinfo.fuzz = 0;
    setup.absinfo.value = 0;
    if (ioctl(fd, UI_ABS_SETUP, &setup) >= 0) {
        return true;
    }
    setLastError(errnoMessage("uinput UI_ABS_SETUP"));
    return false;
}

std::unique_ptr<VirtualGamepad> createVirtualGamepad(
        const std::string &name,
        int vendor,
        int product) {
    auto gamepad = std::make_unique<VirtualGamepad>();
    gamepad->fd = open("/dev/uinput", O_RDWR | O_NONBLOCK | O_CLOEXEC);
    if (gamepad->fd < 0) {
        setLastError(errnoMessage("open /dev/uinput"));
        return nullptr;
    }
    gamepad->wakeFd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);

    const std::array<int, 8> axes = {
            ABS_X, ABS_Y, ABS_Z, ABS_RZ,
            ABS_BRAKE, ABS_GAS, ABS_HAT0X, ABS_HAT0Y
    };

    if (!setCapability(gamepad->fd, UI_SET_EVBIT, EV_KEY, "EV_KEY")
            || !setCapability(gamepad->fd, UI_SET_EVBIT, EV_ABS, "EV_ABS")
            || !setCapability(gamepad->fd, UI_SET_EVBIT, EV_FF, "EV_FF")
            || !setCapability(gamepad->fd, UI_SET_FFBIT, FF_RUMBLE, "FF_RUMBLE")) {
        if (gamepad->wakeFd >= 0) close(gamepad->wakeFd);
        close(gamepad->fd);
        return nullptr;
    }
    for (int key : kVirtualButtonCodes) {
        if (!setCapability(gamepad->fd, UI_SET_KEYBIT, key, "key")) {
            if (gamepad->wakeFd >= 0) close(gamepad->wakeFd);
            close(gamepad->fd);
            return nullptr;
        }
    }
    for (int axis : axes) {
        if (!setCapability(gamepad->fd, UI_SET_ABSBIT, axis, "axis")) {
            if (gamepad->wakeFd >= 0) close(gamepad->wakeFd);
            close(gamepad->fd);
            return nullptr;
        }
    }
    // Symmetric 16-bit stick range with flat=0/fuzz=0 so Android adds zero extra deadzone.
    if (!setAbsoluteAxis(gamepad->fd, ABS_X, -kStickMax, kStickMax, 0)
            || !setAbsoluteAxis(gamepad->fd, ABS_Y, -kStickMax, kStickMax, 0)
            || !setAbsoluteAxis(gamepad->fd, ABS_Z, -kStickMax, kStickMax, 0)
            || !setAbsoluteAxis(gamepad->fd, ABS_RZ, -kStickMax, kStickMax, 0)
            || !setAbsoluteAxis(gamepad->fd, ABS_BRAKE, 0, 255, 0)
            || !setAbsoluteAxis(gamepad->fd, ABS_GAS, 0, 255, 0)
            || !setAbsoluteAxis(gamepad->fd, ABS_HAT0X, -1, 1, 0)
            || !setAbsoluteAxis(gamepad->fd, ABS_HAT0Y, -1, 1, 0)) {
        if (gamepad->wakeFd >= 0) close(gamepad->wakeFd);
        close(gamepad->fd);
        return nullptr;
    }

    uinput_setup setup{};
    setup.id.bustype = BUS_BLUETOOTH;
    setup.id.vendor = static_cast<__u16>(vendor);
    setup.id.product = static_cast<__u16>(product);
    setup.id.version = 1;
    setup.ff_effects_max = kMaxRumbleEffects;
    std::strncpy(setup.name, name.c_str(), sizeof(setup.name) - 1);
    if (ioctl(gamepad->fd, UI_DEV_SETUP, &setup) < 0
            || ioctl(gamepad->fd, UI_DEV_CREATE) < 0) {
        setLastError(errnoMessage("create uinput gamepad"));
        if (gamepad->wakeFd >= 0) close(gamepad->wakeFd);
        close(gamepad->fd);
        return nullptr;
    }
    gamepad->created = true;
    setLastError("");
    return gamepad;
}

void destroyVirtualGamepad(VirtualGamepad *gamepad) {
    if (gamepad == nullptr) {
        return;
    }
    gamepad->stopRumble.store(true, std::memory_order_release);
    signalEventFd(gamepad->wakeFd);
    if (gamepad->wakeFd >= 0) {
        close(gamepad->wakeFd);
        gamepad->wakeFd = -1;
    }
    if (gamepad->fd >= 0) {
        if (gamepad->created) {
            ioctl(gamepad->fd, UI_DEV_DESTROY);
        }
        close(gamepad->fd);
        gamepad->fd = -1;
    }
    delete gamepad;
}

void appendEvent(std::array<input_event, 24> &events, size_t &count,
                 __u16 type, __u16 code, __s32 value) {
    input_event &ev = events[count++];
    ev.type = type;
    ev.code = code;
    ev.value = value;
}

int writeVirtualState(VirtualGamepad *gamepad, const VirtualState &state) {
    if (gamepad == nullptr || gamepad->fd < 0) {
        setLastError("Invalid uinput gamepad");
        return -1;
    }
    std::lock_guard<std::mutex> guard(gamepad->writeMutex);
    const bool firstWrite = !gamepad->hasWrittenState;
    const VirtualState &prev = gamepad->lastState;
    if (!firstWrite && state == prev) {
        return 0;
    }

    std::array<input_event, 24> events{};
    size_t count = 0;

    const uint32_t changedButtons = firstWrite ? 0x7FFFU : (state.buttons ^ prev.buttons);
    if (changedButtons != 0U) {
        for (size_t i = 0; i < kVirtualButtonCodes.size(); ++i) {
            const uint32_t bit = 1U << static_cast<unsigned>(i);
            if ((changedButtons & bit) != 0U) {
                appendEvent(
                        events,
                        count,
                        EV_KEY,
                        static_cast<__u16>(kVirtualButtonCodes[i]),
                        (state.buttons & bit) != 0U ? 1 : 0);
            }
        }
    }

    if (firstWrite || state.hatX != prev.hatX) appendEvent(events, count, EV_ABS, ABS_HAT0X, state.hatX);
    if (firstWrite || state.hatY != prev.hatY) appendEvent(events, count, EV_ABS, ABS_HAT0Y, state.hatY);
    if (firstWrite || state.lx != prev.lx) appendEvent(events, count, EV_ABS, ABS_X, state.lx);
    if (firstWrite || state.ly != prev.ly) appendEvent(events, count, EV_ABS, ABS_Y, state.ly);
    if (firstWrite || state.rx != prev.rx) appendEvent(events, count, EV_ABS, ABS_Z, state.rx);
    if (firstWrite || state.ry != prev.ry) appendEvent(events, count, EV_ABS, ABS_RZ, state.ry);
    if (firstWrite || state.brake != prev.brake) appendEvent(events, count, EV_ABS, ABS_BRAKE, state.brake);
    if (firstWrite || state.gas != prev.gas) appendEvent(events, count, EV_ABS, ABS_GAS, state.gas);

    if (count == 0) {
        return 0;
    }
    appendEvent(events, count, EV_SYN, SYN_REPORT, 0);

    const size_t bytes = count * sizeof(input_event);
    const ssize_t written = write(gamepad->fd, events.data(), bytes);
    if (written == static_cast<ssize_t>(bytes)) {
        gamepad->lastState = state;
        gamepad->hasWrittenState = true;
        return 1;
    }
    setLastError(written < 0 ? errnoMessage("write uinput") : "Short write to /dev/uinput");
    return -1;
}

int readRumbleEvent(VirtualGamepad *gamepad, std::array<jint, 4> &output, int timeoutMs) {
    if (gamepad == nullptr || gamepad->fd < 0
            || gamepad->stopRumble.load(std::memory_order_acquire)) {
        return -1;
    }

    std::array<pollfd, 2> pollFds{};
    nfds_t count = 0;
    pollFds[count++] = {gamepad->fd, POLLIN, 0};
    if (gamepad->wakeFd >= 0) {
        pollFds[count++] = {gamepad->wakeFd, POLLIN, 0};
    }

    int pollResult;
    do {
        pollResult = poll(pollFds.data(), count, timeoutMs);
    } while (pollResult < 0 && errno == EINTR);
    if (pollResult == 0) {
        return 0;
    }
    if (pollResult < 0) {
        setLastError(errnoMessage("poll uinput rumble"));
        return -1;
    }
    if (count > 1 && (pollFds[1].revents & POLLIN) != 0) {
        drainEventFd(gamepad->wakeFd);
        if (gamepad->stopRumble.load(std::memory_order_acquire)) {
            return -1;
        }
    }
    if ((pollFds[0].revents & (POLLERR | POLLHUP | POLLNVAL)) != 0) {
        return -1;
    }
    if ((pollFds[0].revents & POLLIN) == 0) {
        return 0;
    }

    while (true) {
        input_event event{};
        const ssize_t bytes = read(gamepad->fd, &event, sizeof(event));
        if (bytes < 0 && (errno == EAGAIN || errno == EINTR)) {
            return 0;
        }
        if (bytes != static_cast<ssize_t>(sizeof(event))) {
            return -1;
        }

        if (event.type == EV_UINPUT && event.code == UI_FF_UPLOAD) {
            uinput_ff_upload upload{};
            upload.request_id = static_cast<__u32>(event.value);
            if (ioctl(gamepad->fd, UI_BEGIN_FF_UPLOAD, &upload) < 0) {
                continue;
            }
            const int effectId = upload.effect.id;
            if (upload.effect.type == FF_RUMBLE
                    && effectId >= 0 && effectId < kMaxRumbleEffects) {
                gamepad->effects[static_cast<size_t>(effectId)] = upload.effect;
                gamepad->effectValid[static_cast<size_t>(effectId)] = true;
                upload.retval = 0;
            } else {
                upload.retval = -EINVAL;
            }
            ioctl(gamepad->fd, UI_END_FF_UPLOAD, &upload);
            continue;
        }

        if (event.type == EV_UINPUT && event.code == UI_FF_ERASE) {
            uinput_ff_erase erase{};
            erase.request_id = static_cast<__u32>(event.value);
            if (ioctl(gamepad->fd, UI_BEGIN_FF_ERASE, &erase) < 0) {
                continue;
            }
            if (erase.effect_id < kMaxRumbleEffects) {
                gamepad->effectValid[erase.effect_id] = false;
            }
            erase.retval = 0;
            ioctl(gamepad->fd, UI_END_FF_ERASE, &erase);
            continue;
        }

        if (event.type != EV_FF || event.code == FF_GAIN || event.code == FF_AUTOCENTER) {
            continue;
        }
        const int effectId = event.code;
        output[0] = effectId;
        if (event.value == 0) {
            output[1] = 0;
            output[2] = 0;
            output[3] = 0;
            return 1;
        }
        if (effectId < 0 || effectId >= kMaxRumbleEffects
                || !gamepad->effectValid[static_cast<size_t>(effectId)]) {
            continue;
        }
        const ff_effect &effect = gamepad->effects[static_cast<size_t>(effectId)];
        output[1] = effect.u.rumble.strong_magnitude;
        output[2] = effect.u.rumble.weak_magnitude;
        output[3] = effect.replay.length;
        return 1;
    }
}

void scanAndGrabClassicNodes(ClassicHidSilencer &silencer) {
    DIR *dir = opendir("/dev/input");
    if (dir == nullptr) {
        return;
    }
    dirent *entry;
    while ((entry = readdir(dir)) != nullptr) {
        if (std::strncmp(entry->d_name, "event", 5) != 0) {
            continue;
        }
        const std::string path = std::string("/dev/input/") + entry->d_name;
        bool alreadyOpen = false;
        for (const GrabSlot &slot : silencer.slots) {
            if (slot.fd >= 0 && slot.path == path) {
                alreadyOpen = true;
                break;
            }
        }
        if (alreadyOpen) {
            continue;
        }
        const int fd = open(path.c_str(), O_RDONLY | O_NONBLOCK | O_CLOEXEC);
        if (fd < 0) {
            continue;
        }
        input_id id{};
        if (!isJoyConGameInputNode(fd, id)) {
            close(fd);
            continue;
        }
        const size_t idx = (id.product == kJoyConLeftProduct
                || id.product == kJoyCon2LeftProduct) ? 0U : 1U;
        if (silencer.slots[idx].fd >= 0) {
            close(fd);
            continue;
        }
        if (ioctl(fd, EVIOCGRAB, 1) < 0) {
            close(fd);
            continue;
        }
        silencer.slots[idx].fd = fd;
        silencer.slots[idx].path = path;
        silencer.slots[idx].product = id.product;
        __android_log_print(ANDROID_LOG_INFO, kLogTag,
                            "Silenced Classic BT HID node %s (pid=0x%04x)",
                            path.c_str(), id.product);
    }
    closedir(dir);
    silencer.anyGrabbed.store(
            silencer.slots[0].fd >= 0 || silencer.slots[1].fd >= 0,
            std::memory_order_release);
}

void pumpSilencerLoop(ClassicHidSilencer *silencer) {
    if (silencer == nullptr) {
        return;
    }
    scanAndGrabClassicNodes(*silencer);
    std::array<input_event, kDrainBatchSize> discard{};

    while (!silencer->stopRequested.load(std::memory_order_acquire)) {
        std::array<pollfd, 4> fds{};
        nfds_t count = 0;
        int wakeIdx = -1;
        int inotifyIdx = -1;
        std::array<int, 2> slotIdx = {-1, -1};

        if (silencer->wakeFd >= 0) {
            wakeIdx = static_cast<int>(count);
            fds[count++] = {silencer->wakeFd, POLLIN, 0};
        }
        if (silencer->inotifyFd >= 0) {
            inotifyIdx = static_cast<int>(count);
            fds[count++] = {silencer->inotifyFd, POLLIN, 0};
        }
        for (size_t i = 0; i < 2; ++i) {
            if (silencer->slots[i].fd >= 0) {
                slotIdx[i] = static_cast<int>(count);
                fds[count++] = {silencer->slots[i].fd, POLLIN, 0};
            }
        }

        // Wait indefinitely when both sides are grabbed or using inotify; zero busy polling.
        const int timeoutMs = (silencer->inotifyFd >= 0) ? -1 : 1500;
        int res;
        do {
            res = poll(fds.data(), count, timeoutMs);
        } while (res < 0 && errno == EINTR);
        if (res < 0) {
            break;
        }

        if (wakeIdx >= 0 && (fds[static_cast<size_t>(wakeIdx)].revents & POLLIN) != 0) {
            drainEventFd(silencer->wakeFd);
            if (silencer->stopRequested.load(std::memory_order_acquire)) {
                break;
            }
        }
        if (inotifyIdx >= 0 && (fds[static_cast<size_t>(inotifyIdx)].revents & POLLIN) != 0) {
            drainInotifyFd(silencer->inotifyFd);
            scanAndGrabClassicNodes(*silencer);
        }

        for (size_t i = 0; i < 2; ++i) {
            if (slotIdx[i] < 0) {
                continue;
            }
            const short revents = fds[static_cast<size_t>(slotIdx[i])].revents;
            bool disconnected = (revents & (POLLERR | POLLHUP | POLLNVAL)) != 0;
            if (!disconnected && (revents & POLLIN) != 0) {
                while (true) {
                    const ssize_t bytes = read(silencer->slots[i].fd, discard.data(), sizeof(discard));
                    if (bytes < 0 && (errno == EAGAIN || errno == EINTR)) {
                        break;
                    }
                    if (bytes <= 0) {
                        disconnected = true;
                        break;
                    }
                }
            }
            if (disconnected) {
                ioctl(silencer->slots[i].fd, EVIOCGRAB, 0);
                close(silencer->slots[i].fd);
                silencer->slots[i].fd = -1;
                silencer->slots[i].path.clear();
                silencer->anyGrabbed.store(
                        silencer->slots[0].fd >= 0 || silencer->slots[1].fd >= 0,
                        std::memory_order_release);
            }
        }
    }
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_dev_joycon2_bridge_uinput_ShizukuUinputService_nativeLastError(JNIEnv *env, jclass) {
    return toJavaString(env, lastError());
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_joycon2_bridge_uinput_ShizukuUinputService_nativeProbeUinput(JNIEnv *env, jclass) {
    const int fd = open("/dev/uinput", O_RDWR | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) {
        return toJavaString(env, "Error: " + errnoMessage("shell cannot open /dev/uinput"));
    }
    unsigned int version = 0;
    const bool hasVersion = ioctl(fd, UI_GET_VERSION, &version) >= 0;
    close(fd);
    std::ostringstream out;
    out << "/dev/uinput ok";
    if (hasVersion) {
        out << " (v" << version << ")";
    }
    return toJavaString(env, out.str());
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_joycon2_bridge_uinput_ShizukuUinputService_nativeCreateGamepad(
        JNIEnv *env, jclass, jstring name, jint vendor, jint product) {
    if (name == nullptr) {
        setLastError("Virtual gamepad name missing");
        return 0;
    }
    const char *chars = env->GetStringUTFChars(name, nullptr);
    if (chars == nullptr) {
        return 0;
    }
    std::string deviceName(chars);
    env->ReleaseStringUTFChars(name, chars);
    std::unique_ptr<VirtualGamepad> gamepad = createVirtualGamepad(deviceName, vendor, product);
    return static_cast<jlong>(reinterpret_cast<intptr_t>(gamepad.release()));
}

extern "C" JNIEXPORT void JNICALL
Java_dev_joycon2_bridge_uinput_ShizukuUinputService_nativeWakeGamepad(
        JNIEnv *, jclass, jlong handle) {
    VirtualGamepad *gamepad = fromVirtualHandle(handle);
    if (gamepad != nullptr) {
        gamepad->stopRumble.store(true, std::memory_order_release);
        signalEventFd(gamepad->wakeFd);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_dev_joycon2_bridge_uinput_ShizukuUinputService_nativeDestroyGamepad(
        JNIEnv *, jclass, jlong handle) {
    destroyVirtualGamepad(fromVirtualHandle(handle));
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_joycon2_bridge_uinput_ShizukuUinputService_nativeWriteState(
        JNIEnv *,
        jclass,
        jlong handle,
        jint buttons,
        jint hatX,
        jint hatY,
        jint lx,
        jint ly,
        jint rx,
        jint ry,
        jint brake,
        jint gas) {
    VirtualState state{};
    state.buttons = static_cast<uint32_t>(buttons);
    state.hatX = std::clamp(static_cast<int32_t>(hatX), -1, 1);
    state.hatY = std::clamp(static_cast<int32_t>(hatY), -1, 1);
    state.lx = std::clamp(static_cast<int32_t>(lx), -kStickMax, kStickMax);
    state.ly = std::clamp(static_cast<int32_t>(ly), -kStickMax, kStickMax);
    state.rx = std::clamp(static_cast<int32_t>(rx), -kStickMax, kStickMax);
    state.ry = std::clamp(static_cast<int32_t>(ry), -kStickMax, kStickMax);
    state.brake = std::clamp(static_cast<int32_t>(brake), 0, 255);
    state.gas = std::clamp(static_cast<int32_t>(gas), 0, 255);
    return writeVirtualState(fromVirtualHandle(handle), state);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_joycon2_bridge_uinput_ShizukuUinputService_nativeReadRumble(
        JNIEnv *env, jclass, jlong handle, jintArray output, jint timeoutMs) {
    if (output == nullptr || env->GetArrayLength(output) < 4) {
        return -1;
    }
    std::array<jint, 4> result{};
    const int res = readRumbleEvent(fromVirtualHandle(handle), result, static_cast<int>(timeoutMs));
    if (res > 0) {
        env->SetIntArrayRegion(output, 0, static_cast<jsize>(result.size()), result.data());
    }
    return res;
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_joycon2_bridge_uinput_ShizukuUinputService_nativeCreateSilencer(JNIEnv *, jclass) {
    auto silencer = std::make_unique<ClassicHidSilencer>();
    silencer->wakeFd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    silencer->inotifyFd = inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
    if (silencer->inotifyFd >= 0) {
        if (inotify_add_watch(silencer->inotifyFd, "/dev/input", IN_CREATE | IN_ATTRIB) < 0) {
            close(silencer->inotifyFd);
            silencer->inotifyFd = -1;
        }
    }
    return static_cast<jlong>(reinterpret_cast<intptr_t>(silencer.release()));
}

extern "C" JNIEXPORT void JNICALL
Java_dev_joycon2_bridge_uinput_ShizukuUinputService_nativeRunSilencer(
        JNIEnv *, jclass, jlong handle) {
    pumpSilencerLoop(fromSilencerHandle(handle));
}

extern "C" JNIEXPORT void JNICALL
Java_dev_joycon2_bridge_uinput_ShizukuUinputService_nativeStopSilencer(
        JNIEnv *, jclass, jlong handle) {
    ClassicHidSilencer *silencer = fromSilencerHandle(handle);
    if (silencer != nullptr) {
        silencer->stopRequested.store(true, std::memory_order_release);
        signalEventFd(silencer->wakeFd);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_dev_joycon2_bridge_uinput_ShizukuUinputService_nativeDestroySilencer(
        JNIEnv *, jclass, jlong handle) {
    delete fromSilencerHandle(handle);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_joycon2_bridge_uinput_ShizukuUinputService_nativeIsSilencerGrabbed(
        JNIEnv *, jclass, jlong handle) {
    ClassicHidSilencer *silencer = fromSilencerHandle(handle);
    return (silencer != nullptr && silencer->anyGrabbed.load(std::memory_order_acquire))
            ? JNI_TRUE
            : JNI_FALSE;
}
