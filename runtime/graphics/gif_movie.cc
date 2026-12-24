// andropkg: android.graphics.Movie plays GIFs. hwui's GIFMovie.cpp wants giflib; this one has
// Skia's codec, which ImageDecoder uses.
#include <SkBitmap.h>
#include <SkCodec.h>
#include <SkData.h>
#include <SkEncodedImageFormat.h>
#include <SkStream.h>

#include <algorithm>
#include <memory>
#include <vector>

#include "Movie.h"

namespace {

class GifMovie : public Movie {
public:
    explicit GifMovie(std::unique_ptr<SkCodec> codec) : mCodec(std::move(codec)), mFrames(mCodec->getFrameInfo()) {
        for (const auto& f : mFrames) mDuration += Millis(f);
    }

protected:
    bool onGetInfo(Info* info) override {
        info->fDuration = mDuration;
        info->fWidth = mCodec->getInfo().width();
        info->fHeight = mCodec->getInfo().height();
        info->fIsOpaque = mCodec->getInfo().isOpaque();
        return true;
    }
    bool onSetTime(SkMSec time) override {
        int at = 0;
        for (SkMSec end = 0; at + 1 < static_cast<int>(mFrames.size()); at++) {
            end += Millis(mFrames[at]);
            if (time < end) break;
        }
        bool changed = at != mAt;
        mAt = at;
        return changed;
    }
    bool onGetBitmap(SkBitmap* bitmap) override {
        SkImageInfo info = mCodec->getInfo().makeColorType(kN32_SkColorType).makeAlphaType(kPremul_SkAlphaType);
        SkCodec::Options options;
        options.fFrameIndex = std::max(mAt, 0);
        // (The one before is there: the codec draws only what is new in this one.)
        if (mDrawn >= 0 && mDrawn < options.fFrameIndex && options.fFrameIndex < static_cast<int>(mFrames.size()) &&
            mFrames[options.fFrameIndex].fRequiredFrame == mDrawn) {
            options.fPriorFrame = mDrawn;
        }
        if (bitmap->info() != info) {
            if (!bitmap->tryAllocPixels(info)) return false;
            options.fPriorFrame = SkCodec::kNoFrame;
        }
        SkCodec::Result result = mCodec->getPixels(info, bitmap->getPixels(), bitmap->rowBytes(), &options);
        mDrawn = options.fFrameIndex;
        return result == SkCodec::kSuccess || result == SkCodec::kIncompleteInput;
    }

private:
    // (As browsers and Android have it: a picture without a time of its own stays for 100 ms.)
    static SkMSec Millis(const SkCodec::FrameInfo& f) { return f.fDuration > 0 ? f.fDuration : 100; }

    std::unique_ptr<SkCodec> mCodec;
    std::vector<SkCodec::FrameInfo> mFrames;
    SkMSec mDuration = 0;
    int mAt = -1, mDrawn = -1;
};

}  // namespace

Movie* Movie::DecodeStream(SkStreamRewindable* stream) {
    // (The caller's stream goes when this returns.)
    SkDynamicMemoryWStream all;
    char part[4096];
    while (size_t n = stream->read(part, sizeof(part))) all.write(part, n);
    std::unique_ptr<SkCodec> codec = SkCodec::MakeFromData(all.detachAsData());
    if (!codec || codec->getEncodedFormat() != SkEncodedImageFormat::kGIF) return nullptr;
    return new GifMovie(std::move(codec));
}
