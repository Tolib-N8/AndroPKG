// andropkg: CanvasContext (andropkg_canvas_context.h), after hwui's renderthread/CanvasContext.cpp
// and pipeline/skia/SkiaPipeline.cpp.
#include "andropkg_canvas_context.h"

#include <SkCanvas.h>
#include <SkColorSpace.h>
#include <SkSurface.h>
#include <include/gpu/GrDirectContext.h>
#include <include/gpu/GrRecordingContext.h>
#include <log/log.h>
#include <math.h>

#include <algorithm>
#include <atomic>
#include <utility>

#include "FrameInfo.h"
#include "LightingInfo.h"
#include "Properties.h"
#include "RootRenderNode.h"
#include "pipeline/skia/RenderNodeDrawable.h"
#include "pipeline/skia/SkiaDisplayList.h"
#include "pipeline/skia/SkiaLayer.h"
#include "src/core/SkImagePriv.h"

namespace android::uirenderer::renderthread {

// (Only a class of this name may make one.)
class RenderThread {
public:
    static TimeLord& timeLord() {
        static TimeLord* clock = new TimeLord;
        return *clock;
    }
};

CanvasContext::CanvasContext(RootRenderNode* root) {
    root->makeRoot();
    mNodes.emplace_back(root);
    mAnimations.reset(ContextFactoryImpl(root).createAnimationContext(RenderThread::timeLord()));
}

CanvasContext::~CanvasContext() {
    destroy();
    for (auto& node : mNodes) node->clearRoot();
}

void CanvasContext::addRenderNode(RenderNode* node, bool front) {
    node->makeRoot();
    mNodes.emplace(front ? mNodes.begin() : mNodes.end(), node);
}

void CanvasContext::removeRenderNode(RenderNode* node) {
    auto at = std::find(mNodes.begin(), mNodes.end(), node);
    if (at == mNodes.end()) return;
    node->clearRoot();
    mNodes.erase(at);
}

void CanvasContext::stopDrawing() { mAnimations->pauseAnimators(); }

bool CanvasContext::pinImages(std::vector<SkImage*>& images) {
    if (!mTarget.gpu) return true;  // (they are drawn at once)
    for (SkImage* image : images) {
        if (!SkImage_pinAsTexture(image, mTarget.gpu)) return mPinned = false;
        mPinnedImages.push_back(sk_ref_sp(image));
        mPinnedOn = mTarget.gpu;
    }
    return true;
}

void CanvasContext::unpinImages() {
    for (auto& image : std::exchange(mPinnedImages, {})) SkImage_unpinAsTexture(image.get(), mPinnedOn);
}

void CanvasContext::destroyHardwareResources() {
    stopDrawing();
    unpinImages();
    mLayers.clear();
    for (auto& node : mNodes) node->destroyHardwareResources();
}

void CanvasContext::destroy() {
    destroyHardwareResources();
    mAnimations->destroy();
}

int CanvasContext::sync(TreeInfo::TraversalMode mode, const int64_t* frameInfo, const Target& target) {
    // Each frame its own, whichever renderer's it is: a node of two trees is seen in both.
    static std::atomic<int64_t> damageId{1};
    auto info = [frameInfo](FrameInfoIndex i) { return frameInfo[static_cast<int>(i)]; };
    if (frameInfo) {
        RenderThread::timeLord().vsyncReceived(info(FrameInfoIndex::Vsync), info(FrameInfoIndex::IntendedVsync),
                                               info(FrameInfoIndex::FrameTimelineVsyncId),
                                               info(FrameInfoIndex::FrameDeadline),
                                               info(FrameInfoIndex::FrameInterval));
    } else {
        nsecs_t now = systemTime(SYSTEM_TIME_MONOTONIC);
        RenderThread::timeLord().vsyncReceived(now, now, UiFrameInfoBuilder::INVALID_VSYNC_ID,
                                               UiFrameInfoBuilder::UNKNOWN_DEADLINE,
                                               RenderThread::timeLord().frameIntervalNanos());
    }
    mTarget = target;
    if (mode == TreeInfo::MODE_FULL) {
        unpinImages();
        mPinned = true;
    }
    TreeInfo tree(mode, *this);
    tree.damageAccumulator = &mDamage;
    tree.layerUpdateQueue = &mLayers;
    tree.damageGenerationId = damageId++;
    mAnimations->startFrame(mode);
    for (size_t i = 0; i < mNodes.size(); i++) {
        sp<RenderNode> node = mNodes[i];  // (a listener may change the list)
        node->prepareTree(tree);
    }
    mAnimations->runRemainingAnimations(tree);

    int result = 0;
    if (target.width <= 0 || target.height <= 0) {
        result |= kLostSurface | kDropped;
    } else if (mStopped) {
        result |= kStopped | kDropped;
    }
    // (A picture whose time has passed has a delay below zero, which isn't "none".)
    const nsecs_t delay = tree.out.animatedImageDelay;
    mNextFrameDelay = delay == TreeInfo::Out::kNoAnimatedImageDelay ? -1 : std::max<nsecs_t>(delay, 0);
    mAnimates = tree.out.hasAnimations;
    if (mAnimates) mNextFrameDelay = -1;
    if (tree.out.requiresUiRedraw) result |= kUiRedraw;  // (it has a listener in Java)
    return result;
}

SkRect CanvasContext::takeDamage() {
    SkRect dirty;
    mDamage.finish(&dirty);
    return dirty;
}

bool CanvasContext::createOrUpdateLayer(RenderNode* node, const DamageAccumulator& damage, ErrorHandler* errors) {
    const int width = static_cast<int>(ceilf(node->getWidth() / float(LAYER_SIZE)) * LAYER_SIZE);
    const int height = static_cast<int>(ceilf(node->getHeight() / float(LAYER_SIZE)) * LAYER_SIZE);
    SkSurface* layer = node->getLayerSurface();
    // (One that was made for another kind of surface is of no use on this one.)
    if (layer && layer->width() == width && layer->height() == height &&
        layer->recordingContext() == static_cast<GrRecordingContext*>(mTarget.gpu)) {
        return false;
    }
    SkImageInfo info = SkImageInfo::Make(width, height, kRGBA_8888_SkColorType, kPremul_SkAlphaType,
                                         SkColorSpace::MakeSRGB());
    node->setLayerSurface(mTarget.gpu ? SkSurface::MakeRenderTarget(mTarget.gpu, skgpu::Budgeted::kYes, info)
                                      : SkSurface::MakeRaster(info));
    if (node->getLayerSurface()) {
        Matrix4 inWindow;
        damage.computeCurrentTransform(&inWindow);
        node->getSkiaLayer()->inverseTransformInWindow.loadInverse(inWindow);
    } else if (errors) {
        errors->onError(std::string("Unable to create layer for ") + node->getName() + ", size " +
                        std::to_string(width) + "x" + std::to_string(height));
    }
    return true;
}

void CanvasContext::renderLayers() {
    for (const auto& entry : mLayers.entries()) {
        RenderNode* node = entry.renderNode.get();
        SkSurface* surface = node->getLayerSurface();
        // (It may have left the tree, or have no layer any more, since a frame that was not drawn.)
        if (!surface || surface->recordingContext() != static_cast<GrRecordingContext*>(mTarget.gpu)) continue;
        if (!node->getDisplayList() || node->getDisplayList().isEmpty()) continue;
        SkCanvas* canvas = surface->getCanvas();
        SkAutoCanvasRestore restore(canvas, true);
        canvas->clipIRect(entry.damage.toSkIRect());

        // The light is where it is in the window.
        const Vector3 light(LightingInfo::getLightCenterRaw());
        Vector3 inLayer(light);
        node->getSkiaLayer()->inverseTransformInWindow.mapPoint3d(inLayer);
        LightingInfo::setLightCenterRaw(inLayer);

        const RenderProperties& props = node->properties();
        if (!props.getClipToBounds() || !canvas->quickReject(SkRect::MakeWH(props.getWidth(), props.getHeight()))) {
            node->getSkiaLayer()->hasRenderedSinceRepaint = false;
            canvas->clear(SK_ColorTRANSPARENT);
            skiapipeline::RenderNodeDrawable content(node, canvas, /*composeLayer=*/false);
            content.forceDraw(canvas);
        }
        LightingInfo::setLightCenterRaw(light);
    }
    mLayers.clear();
}

void CanvasContext::draw(SkCanvas* canvas, const SkIRect& clip) {
    LightingInfo::updateLighting(mLightGeometry, mLightInfo);
    renderLayers();
    SkAutoCanvasRestore restore(canvas, true);
    canvas->clipIRect(clip);
    canvas->clear(SK_ColorTRANSPARENT);
    for (const auto& node : mNodes) {
        if (node->nothingToDraw()) continue;
        skiapipeline::RenderNodeDrawable root(node.get(), canvas);
        root.draw(canvas);
    }
}

}  // namespace android::uirenderer::renderthread
