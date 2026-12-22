// CabinEQ native DSP engine.
//
// Signal chain (interleaved stereo float):
//   [resample source rate -> output rate]  (only when they differ; see resampler.h)
//   -> preamp (smoothed) -> N biquads (EQ: shelves + peaking, designed in Kotlin)
//   -> output guard (low-pass, lossy outputs only) -> lookahead true-peak limiter
//   -> hard safety clip at 0 dBFS
//
// Resampling first means the EQ runs at the rate the device actually mixes at, and the
// limiter is still the last stage, so the output peaks are still bounded.
//
// Threading: setParams() is called from the control thread (10 Hz); process() runs on
// the audio thread. Parameters are handed over through a mutex the audio thread only
// ever try_lock()s, so the audio thread never blocks.
#pragma once

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <mutex>
#include <vector>

#include "resampler.h"

namespace cabin {

constexpr int kMaxBands = 32;   // the user's 10 bands plus a cabin correction of up to ~12

struct BiquadCoeffs {
    double b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0;
};

// Transposed direct form II, double precision (float biquads at 31 Hz / 48 kHz are noisy).
struct BiquadState {
    double z1 = 0, z2 = 0;

    inline double process(const BiquadCoeffs& c, double x) {
        const double y = c.b0 * x + z1;
        z1 = c.b1 * x - c.a1 * y + z2;
        z2 = c.b2 * x - c.a2 * y;
        return y;
    }
};

struct Params {
    int bandCount = 0;
    std::array<BiquadCoeffs, kMaxBands> coeffs{};
    float preampLin = 1.0f;
    float limiterThresholdLin = 0.891f;  // -1 dBFS
    // Optional output low-pass (the Bluetooth guard): listeners hearing crackle over A2DP are
    // hearing content the codec cannot reproduce, so removing it before the codec is honest.
    int guardCount = 0;
    std::array<BiquadCoeffs, 2> guard{};
};

/** 6-tap Hann-windowed sinc at the three quarter-sample points: ~0.1 dB true-peak estimate. */
struct TruePeakKernel {
    float c[3][6]{};
    TruePeakKernel() {
        for (int j = 0; j < 3; ++j) {
            const double t = 0.25 * (j + 1);
            double sum = 0.0;
            for (int k = 0; k < 6; ++k) {
                const double x = (k - 2) - t;
                const double s = std::fabs(x) < 1e-9 ? 1.0 : std::sin(M_PI * x) / (M_PI * x);
                const double w = 0.5 + 0.5 * std::cos(M_PI * x / 3.0);
                c[j][k] = static_cast<float>(s * w);
                sum += c[j][k];
            }
            for (int k = 0; k < 6; ++k) c[j][k] = static_cast<float>(c[j][k] / sum);
        }
    }
    static const TruePeakKernel& get() {
        static const TruePeakKernel k;
        return k;
    }
    /** Highest |value| at t[2], t[3] and between them, from the six samples around. */
    inline float peak(const float* t) const {
        float m = std::max(std::fabs(t[2]), std::fabs(t[3]));
        for (int j = 0; j < 3; ++j) {
            float acc = 0.0f;
            for (int k = 0; k < 6; ++k) acc += c[j][k] * t[k];
            m = std::max(m, std::fabs(acc));
        }
        return m;
    }
};

// Lookahead true-peak limiter.
//
// Loud masters touch the threshold on nearly every bass cycle. A gain that dips and recovers
// within each cycle wobbles whatever plays above the bass, and on a clean high note that is
// heard as roughness or crackle. So the gain
//   - holds: the lowest gain needed over the last [holdMs], long enough to span the gap between
//     two peaks of a low note, so it sits still instead of following the waveform;
//   - recovers slowly;
//   - moves smoothly: two running averages in a row, spanning the lookahead, leave no corners.
// Every value averaged for a peak is already at or below what that peak needs, so no peak gets
// past the threshold however fast it arrives.
class Limiter {
public:
    void prepare(float sampleRate, float lookaheadMs, float holdMs, float releaseMs) {
        const int look = std::max(4, static_cast<int>(sampleRate * lookaheadMs / 1000.0f));
        a_.resize(look / 2 + 1);
        b_.resize(look - look / 2);          // a + b - 1 = look
        delay_ = look + 2;                   // the peak estimate itself needs three samples
        hold_ = std::max(delay_, static_cast<int>(sampleRate * holdMs / 1000.0f));
        bufL_.assign(delay_, 0.0f);
        bufR_.assign(delay_, 0.0f);
        minAt_.assign(hold_ + 1, 0);
        minOf_.assign(hold_ + 1, 1.0f);
        head_ = count_ = pos_ = 0;
        now_ = 0;
        env_ = 1.0;
        release_ = std::exp(-1.0 / (sampleRate * releaseMs / 1000.0));
    }

    inline void process(float& l, float& r, float threshold) {
        for (int k = 0; k < 5; ++k) { tL_[k] = tL_[k + 1]; tR_[k] = tR_[k + 1]; }
        tL_[5] = l;
        tR_[5] = r;
        float big = 0.0f;
        for (int k = 0; k < 6; ++k) big = std::max(big, std::max(std::fabs(tL_[k]), std::fabs(tR_[k])));
        float need = 1.0f;
        if (big * 2.0f > threshold) {        // six quieter samples cannot hide a peak that high
            const float peak = std::max(kernel_.peak(tL_), kernel_.peak(tR_));
            if (peak > threshold) need = threshold / peak;
        }

        // Lowest gain needed over the hold time (a monotonic queue: constant cost per sample).
        const int cap = static_cast<int>(minOf_.size());
        while (count_ > 0 && minOf_[(head_ + count_ - 1) % cap] >= need) --count_;
        if (count_ > 0 && now_ - minAt_[head_] >= hold_) { head_ = (head_ + 1) % cap; --count_; }
        const int tail = (head_ + count_) % cap;
        minOf_[tail] = need;
        minAt_[tail] = now_++;
        ++count_;
        const double held = minOf_[head_];

        env_ = held < env_ ? held : held + (env_ - held) * release_;
        const float gain = static_cast<float>(b_.next(a_.next(env_)));
        minGain_ = std::min(minGain_, gain);

        const float dl = bufL_[pos_], dr = bufR_[pos_];
        bufL_[pos_] = l;
        bufR_[pos_] = r;
        if (++pos_ == delay_) pos_ = 0;
        l = dl * gain;
        r = dr * gain;
    }

    float takeMinGain() {
        const float g = minGain_;
        minGain_ = 1.0f;
        return g;
    }

private:
    struct RunningMean {
        std::vector<double> v;
        double sum = 0.0;
        size_t at = 0;
        void resize(int n) { v.assign(std::max(1, n), 1.0); sum = static_cast<double>(v.size()); at = 0; }
        inline double next(double x) {
            sum += x - v[at];
            v[at] = x;
            if (++at == v.size()) {          // once per lap, so rounding never builds up
                at = 0;
                sum = 0.0;
                for (const double y : v) sum += y;
            }
            return sum / static_cast<double>(v.size());
        }
    };

    const TruePeakKernel& kernel_ = TruePeakKernel::get();
    float tL_[6]{}, tR_[6]{};
    std::vector<float> bufL_, bufR_;
    int delay_ = 1, pos_ = 0;
    std::vector<float> minOf_;
    std::vector<int64_t> minAt_;
    int hold_ = 1, head_ = 0, count_ = 0;
    int64_t now_ = 0;
    RunningMean a_, b_;
    double env_ = 1.0, release_ = 0.999;
    float minGain_ = 1.0f;
};

/** Counts jumps that tower over the recent ones (a tone has big jumps too, but steadily). */
struct ClickDetector {
    float prev = 0.0f, env = 0.0f;
    long seen = 0;
    inline bool next(float x) {
        const float d = std::fabs(x - prev);
        const bool click = seen > 480 && d > 0.1f && d > 4.0f * env;
        env = std::max(d, env * 0.9958f);    // ~5 ms
        ++seen;
        prev = x;
        return click;
    }
};

class Engine {
public:
    explicit Engine(float sampleRate) : sampleRate_(sampleRate) {
        limiter_.prepare(sampleRate, 5.0f, 15.0f, 150.0f);
    }

    /** Rate of the stream we are fed; sets up (or tears down) the resampler. */
    void setInputRate(int inRate) {
        if (inRate == inputRate_) return;
        inputRate_ = inRate;
        resampler_.configure(inRate, static_cast<int>(std::lround(sampleRate_)));
    }

    int maxOutputFrames(int inFrames) const {
        return resampler_.active() ? resampler_.maxOutputFrames(inFrames) : inFrames;
    }

    /**
     * Resamples (when needed) into [out], then runs the chain in place. Returns how many
     * frames [out] holds — the caller writes exactly that many to the AudioTrack.
     */
    int process(const float* in, int inFrames, float* out, int outCap) {
        if (resampler_.active()) {
            const int n = resampler_.process(in, inFrames, out, outCap);
            processCore(out, n);
            return n;
        }
        const int n = std::min(inFrames, outCap);
        if (out != in) std::memcpy(out, in, static_cast<size_t>(n) * 2 * sizeof(float));
        processCore(out, n);
        return n;
    }

    /** Empties the resampler's tail at the end of a track. Returns frames written. */
    int flush(float* out, int outCap) {
        if (!resampler_.active()) return 0;
        const int n = resampler_.flush(out, outCap);
        processCore(out, n);
        return n;
    }

    void setParams(const Params& p) {
        std::lock_guard<std::mutex> lock(mutex_);
        pending_ = p;
        dirty_.store(true, std::memory_order_release);
    }

    /**
     * Ramps the output up from silence over `frames`. Called whenever playback (re)starts —
     * a track, a seek, a rebuilt sink — because starting mid-waveform at full amplitude is a
     * step, and a step is a click. 15 ms is inaudible on music and long enough to hide it.
     */
    void fadeIn(int frames) {
        fadeLeft_ = std::max(1, frames);
        fadeTotal_ = fadeLeft_;
        fadeGain_ = 0.0f;
    }

    void processCore(float* interleaved, int frames) {
        if (frames <= 0) return;
        enableFlushToZero();
        pickUpParams();

        const float target = active_.preampLin;
        const float step = frames > 0 ? (target - preamp_) / static_cast<float>(frames) : 0.0f;
        const int bands = active_.bandCount;
        const int guardCount = active_.guardCount;
        const float threshold = active_.limiterThresholdLin;
        float inPeak = 0.0f, outPeak = 0.0f;
        int sourceClicks = 0;

        for (int i = 0; i < frames; ++i) {
            float l = interleaved[2 * i];
            float r = interleaved[2 * i + 1];
            if (!std::isfinite(l)) l = 0.0f;
            if (!std::isfinite(r)) r = 0.0f;
            inPeak = std::max(inPeak, std::max(std::fabs(l), std::fabs(r)));

            if (inClicks_.next(l)) ++sourceClicks;

            preamp_ += step;
            double dl = static_cast<double>(l) * preamp_;
            double dr = static_cast<double>(r) * preamp_;
            for (int b = 0; b < bands; ++b) {
                dl = stateL_[b].process(active_.coeffs[b], dl);
                dr = stateR_[b].process(active_.coeffs[b], dr);
            }
            // Self-heal: a non-finite value (bad input or coefficients) would otherwise stay
            // in the filter state forever and turn everything after it into silent NaN.
            if (!std::isfinite(dl) || !std::isfinite(dr)) {
                for (int b = 0; b < bands; ++b) {
                    stateL_[b] = BiquadState{};
                    stateR_[b] = BiquadState{};
                }
                dl = 0.0;
                dr = 0.0;
                nonFinite_.fetch_add(1, std::memory_order_relaxed);
            }
            l = static_cast<float>(dl);
            r = static_cast<float>(dr);

            // Before the limiter: a low-pass after it can raise the peaks the limiter just set.
            if (guardCount > 0) {
                double gl = l, gr = r;
                for (int g = 0; g < guardCount; ++g) {
                    gl = guardL_[g].process(active_.guard[g], gl);
                    gr = guardR_[g].process(active_.guard[g], gr);
                }
                l = static_cast<float>(gl);
                r = static_cast<float>(gr);
            }

            limiter_.process(l, r, threshold);

            l = std::clamp(l, -1.0f, 1.0f);
            r = std::clamp(r, -1.0f, 1.0f);

            if (fadeLeft_ > 0) {
                // Linear ramp 0 -> 1 over the requested window.
                fadeGain_ += 1.0f / static_cast<float>(fadeTotal_);
                if (--fadeLeft_ == 0) fadeGain_ = 1.0f;
                l *= fadeGain_;
                r *= fadeGain_;
            }

            outPeak = std::max(outPeak, std::max(std::fabs(l), std::fabs(r)));

            interleaved[2 * i] = l;
            interleaved[2 * i + 1] = r;
        }
        preamp_ = target;

        meterBlock(interleaved, frames);

        // Peak-hold meters until the UI reads them. The gain refresh keeps the min-gain
        // display honest even when the limiter never engages.
        if (sourceClicks > 0) sourceClicks_.fetch_add(sourceClicks, std::memory_order_relaxed);
        atomicMax(inPeak_, inPeak);
        atomicMax(outPeak_, outPeak);
        atomicMin(minGain_, limiter_.takeMinGain());
    }

    /** out = [in peak, out peak, min limiter gain, true peak, clicks out, clicks in the source]. */
    void readMeters(float* out) {
        out[0] = inPeak_.exchange(0.0f);
        out[1] = outPeak_.exchange(0.0f);
        out[2] = minGain_.exchange(1.0f);
        out[3] = truePeak_.exchange(0.0f);
        out[4] = static_cast<float>(clicks_.exchange(0));
        out[5] = static_cast<float>(sourceClicks_.exchange(0));
    }

    float sampleRate() const { return sampleRate_; }

private:
    /**
     * Two things the peak meters cannot show: the true peak (what the DAC's reconstruction
     * filter sees between samples) and clicks. A click is a jump that is large *relative to
     * the recent signal* — a genuinely fast high-frequency signal has big jumps everywhere,
     * so an absolute threshold would flag every cymbal.
     */
    void meterBlock(const float* y, int frames) {
        if (frames <= 0) return;
        const TruePeakKernel& kernel = TruePeakKernel::get();
        float tp = 0.0f;
        int clicks = 0;
        for (int i = 0; i < frames; ++i) {
            if (outClicks_.next(y[2 * i])) ++clicks;
            if (i + 3 < frames && i >= 2) {
                float t[6];
                for (int k = 0; k < 6; ++k) t[k] = y[2 * (i - 2 + k)];
                tp = std::max(tp, kernel.peak(t));
            }
        }
        atomicMax(truePeak_, tp);
        if (clicks > 0) clicks_.fetch_add(clicks, std::memory_order_relaxed);
    }

    void pickUpParams() {
        if (!dirty_.load(std::memory_order_acquire)) return;
        if (!mutex_.try_lock()) return;  // control thread is writing; take it next block
        const int oldBands = active_.bandCount;
        const int oldGuardCount = active_.guardCount;
        active_ = pending_;
        dirty_.store(false, std::memory_order_relaxed);
        mutex_.unlock();
        // Bands that were just switched on start from a clean state.
        for (int b = oldBands; b < active_.bandCount; ++b) {
            stateL_[b] = BiquadState{};
            stateR_[b] = BiquadState{};
        }
        // Same for the output guard: re-enabling it must not ring with old samples.
        if (active_.guardCount != oldGuardCount) {
            for (int g = 0; g < 2; ++g) {
                guardL_[g] = BiquadState{};
                guardR_[g] = BiquadState{};
            }
        }
    }

    static void enableFlushToZero() {
#if defined(__aarch64__)
        uint64_t fpcr;
        asm volatile("mrs %0, fpcr" : "=r"(fpcr));
        if (!(fpcr & (1ULL << 24))) {
            fpcr |= (1ULL << 24);
            asm volatile("msr fpcr, %0" : : "r"(fpcr));
        }
#endif
    }

    static void atomicMax(std::atomic<float>& a, float v) {
        float cur = a.load(std::memory_order_relaxed);
        while (v > cur && !a.compare_exchange_weak(cur, v, std::memory_order_relaxed)) {}
    }

    static void atomicMin(std::atomic<float>& a, float v) {
        float cur = a.load(std::memory_order_relaxed);
        while (v < cur && !a.compare_exchange_weak(cur, v, std::memory_order_relaxed)) {}
    }

    const float sampleRate_;   // the rate we process (and output) at
    int inputRate_ = 0;        // the rate the decoder hands us
    Resampler resampler_;
    std::mutex mutex_;
    std::atomic<bool> dirty_{false};
    Params pending_{};
    Params active_{};

    std::array<BiquadState, kMaxBands> stateL_{}, stateR_{};
    std::array<BiquadState, 2> guardL_{}, guardR_{};
    float preamp_ = 1.0f;
    Limiter limiter_;

    std::atomic<float> inPeak_{0.0f}, outPeak_{0.0f}, minGain_{1.0f}, truePeak_{0.0f};
    std::atomic<int> clicks_{0};
    std::atomic<int> sourceClicks_{0};
    ClickDetector inClicks_, outClicks_;
    int fadeLeft_ = 0, fadeTotal_ = 1;
    float fadeGain_ = 1.0f;
    std::atomic<uint32_t> nonFinite_{0};  // count of self-heals, for debugging
};

}  // namespace cabin
