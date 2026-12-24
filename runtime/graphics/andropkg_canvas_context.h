// andropkg: what draws a window's (or any Surface's) tree of RenderNodes. It has the name and the
// place that hwui gives it, renderthread/CanvasContext.h, and what the rest of hwui asks of that
// one; the frame itself is window_jni.cc's: the surface, its buffers and the locks.
//
// A frame is synced on the thread that asks for it (HardwareRenderer.syncAndDrawFrame), and may
// then be drawn on another (the render thread) while the views record the next: the nodes keep what
// was recorded apart from what is drawn. The views' display lists are recorded once and played as
// often as needed; only what changed (DamageAccumulator) is drawn again.
#pragma once

#include <SkRect.h>
#include <SkRefCnt.h>
#include <SkSize.h>

#include <memory>
#include <vector>

#include "AnimationContext.h"
#include "DamageAccumulator.h"
#include "FrameMetricsObserver.h"
#include "LayerUpdateQueue.h"
#include "Lighting.h"
#include "RenderNode.h"
#include "TreeInfo.h"
#include "renderthread/TimeLord.h"

class GrDirectContext;
class SkCanvas;
class SkImage;

namespace android::uirenderer {

class RootRenderNode;

namespace renderthread {

class CanvasContext {
public:
    explicit CanvasContext(RootRenderNode* root);
    ~CanvasContext();

    // What it draws into next.
    struct Target {
        int width = 0, height = 0;       // 0: there is no surface
        GrDirectContext* gpu = nullptr;  // null: a surface in memory
        int64_t frameNumber = 0;
    };
    // Brings what draws up to date with what was recorded, and runs the animations. The result is
    // HardwareRenderer.syncAndDrawFrame's: kUiRedraw... `frameInfo`: a FrameInfo's 12 numbers.
    enum { kUiRedraw = 1, kLostSurface = 2, kStopped = 4, kDropped = 8 };
    int sync(TreeInfo::TraversalMode mode, const int64_t* frameInfo, const Target& target);
    // Something in the tree moves without the views (ripples, spinners): the next frame has its next step.
    bool animates() const { return mAnimates; }
    // When a picture in the tree has its next frame (ns from now); -1: never, or something animates.
    nsecs_t nextFrameDelay() const { return mNextFrameDelay; }
    // What has changed since this was asked last.
    SkRect takeDamage();
    // Draws the layers that changed, then the tree, within `clip`.
    void draw(SkCanvas* canvas, const SkIRect& clip);

    void addRenderNode(RenderNode* node, bool front);
    void removeRenderNode(RenderNode* node);
    void setLightGeometry(const Vector3& center, float radius) { mLightGeometry = {center, radius}; }
    void setLightAlpha(uint8_t ambient, uint8_t spot) { mLightInfo = {ambient, spot}; }
    void setForceDark(bool on) { mForceDark = on; }
    void setStopped(bool stopped) { mStopped = stopped; }
    void stopDrawing();
    void destroyHardwareResources();
    void destroy();

    std::vector<sp<FrameMetricsObserver>> observers;

    // hwui's:
    bool createOrUpdateLayer(RenderNode* node, const DamageAccumulator& damage, ErrorHandler* errors);
    void markLayerInUse(RenderNode*) {}  // (none is made before it is in the tree)
    int64_t getFrameNumber() const { return mTarget.frameNumber; }
    bool useForceDark() const { return mForceDark; }
    SkISize getNextFrameSize() const { return {mTarget.width, mTarget.height}; }
    GrDirectContext* getGrContext() const { return mTarget.gpu; }
    // Bitmaps that the app may change go to the GPU as they are now.
    bool pinImages(std::vector<SkImage*>& images);
    void unpinImages();
    // Whether they have: else the frame is to be drawn before the app goes on.
    bool pinned() const { return mPinned; }

private:
    void renderLayers();

    std::vector<sp<RenderNode>> mNodes;
    std::unique_ptr<AnimationContext> mAnimations;
    DamageAccumulator mDamage;
    LayerUpdateQueue mLayers;
    LightGeometry mLightGeometry = {{0, 0, 0}, 0};
    LightInfo mLightInfo;
    Target mTarget;
    nsecs_t mNextFrameDelay = -1;
    std::vector<sk_sp<SkImage>> mPinnedImages;
    GrDirectContext* mPinnedOn = nullptr;
    bool mForceDark = false, mStopped = false, mPinned = true, mAnimates = false;
};

}  // namespace renderthread
}  // namespace android::uirenderer
