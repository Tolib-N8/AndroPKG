// andropkg: android.graphics.pdf.PdfRenderer on CoreGraphics, which has a PDF reader (hwui's
// PdfRenderer.cpp wants pdfium). PdfDocument, the writer, is hwui's own on Skia's PDF backend.
#include <CoreGraphics/CoreGraphics.h>
#include <SkBitmap.h>
#include <SkMatrix.h>
#include <unistd.h>

#include "Bitmap.h"
#include "GraphicsJNI.h"

namespace android {
namespace {

struct {
  jfieldID x, y;
} gPoint;

struct Page {
  CGPDFPageRef page;
  CGSize size;  // as shown: rotated, in points
};

size_t ReadAt(void* info, void* buffer, off_t position, size_t count) {
  size_t done = 0;
  while (done < count) {
    ssize_t n = TEMP_FAILURE_RETRY(pread(static_cast<int>(reinterpret_cast<intptr_t>(info)), static_cast<char*>(buffer) + done,
                                         count - done, position + static_cast<off_t>(done)));
    if (n <= 0) break;
    done += static_cast<size_t>(n);
  }
  return done;
}

CGPDFDocumentRef Document(jlong ptr) { return reinterpret_cast<CGPDFDocumentRef>(ptr); }

jlong Open(JNIEnv* env, jclass, jint fd, jlong size) {
  static const CGDataProviderDirectCallbacks kFile = {0, nullptr, nullptr, ReadAt, nullptr};
  CGDataProviderRef file = CGDataProviderCreateDirect(reinterpret_cast<void*>(static_cast<intptr_t>(fd)), size, &kFile);
  CGPDFDocumentRef document = file != nullptr ? CGPDFDocumentCreateWithProvider(file) : nullptr;
  CGDataProviderRelease(file);
  if (document == nullptr) {
    jniThrowException(env, "java/io/IOException", "file not in PDF format or corrupted");
    return -1;
  }
  if (!CGPDFDocumentIsUnlocked(document)) {
    CGPDFDocumentRelease(document);
    jniThrowException(env, "java/lang/SecurityException", "password required or incorrect password");
    return -1;
  }
  return reinterpret_cast<jlong>(document);
}

void Close(JNIEnv*, jclass, jlong document) { CGPDFDocumentRelease(Document(document)); }

jint PageCount(JNIEnv*, jclass, jlong document) { return static_cast<jint>(CGPDFDocumentGetNumberOfPages(Document(document))); }

// The document may ask to be printed as large as it is.
jboolean ScaleForPrinting(JNIEnv*, jclass, jlong document) {
  CGPDFDictionaryRef preferences;
  const char* scaling;
  CGPDFDictionaryRef catalog = CGPDFDocumentGetCatalog(Document(document));
  return catalog == nullptr || !CGPDFDictionaryGetDictionary(catalog, "ViewerPreferences", &preferences) ||
         !CGPDFDictionaryGetName(preferences, "PrintScaling", &scaling) || strcmp(scaling, "None") != 0;
}

jlong OpenPage(JNIEnv* env, jclass, jlong document, jint index, jobject outSize) {
  CGPDFPageRef page = CGPDFDocumentGetPage(Document(document), static_cast<size_t>(index) + 1);
  if (page == nullptr) {
    jniThrowException(env, "java/lang/IllegalStateException", "cannot load page");
    return -1;
  }
  CGSize size = CGPDFPageGetBoxRect(page, kCGPDFCropBox).size;  // (within the media box)
  if (CGPDFPageGetRotationAngle(page) % 180 != 0) size = CGSizeMake(size.height, size.width);
  env->SetIntField(outSize, gPoint.x, static_cast<jint>(size.width));
  env->SetIntField(outSize, gPoint.y, static_cast<jint>(size.height));
  return reinterpret_cast<jlong>(new Page{CGPDFPageRetain(page), size});
}

void ClosePage(JNIEnv*, jclass, jlong ptr) {
  Page* page = reinterpret_cast<Page*>(ptr);
  CGPDFPageRelease(page->page);
  delete page;
}

void RenderPage(JNIEnv* env, jclass, jlong, jlong pagePtr, jlong bitmapPtr, jint left, jint top, jint right, jint bottom,
                jlong transformPtr, jint) {
  const Page& page = *reinterpret_cast<Page*>(pagePtr);
  SkBitmap bitmap;
  bitmap::toBitmap(bitmapPtr).getSkBitmap(&bitmap);
  SkScalar m[6];
  if (!reinterpret_cast<SkMatrix*>(transformPtr)->asAffine(m)) {
    jniThrowException(env, "java/lang/IllegalArgumentException",
                      "transform matrix has perspective. Only affine matrices are allowed.");
    return;
  }
  if (bitmap.getPixels() == nullptr) return;
  CGColorSpaceRef rgb = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
  CGContextRef context = CGBitmapContextCreate(bitmap.getPixels(), bitmap.width(), bitmap.height(), 8, bitmap.rowBytes(), rgb,
                                               static_cast<uint32_t>(kCGImageAlphaPremultipliedLast) |
                                                   static_cast<uint32_t>(kCGBitmapByteOrder32Big));
  CGColorSpaceRelease(rgb);
  if (context == nullptr) return;
  CGContextSetInterpolationQuality(context, kCGInterpolationHigh);
  CGContextSetShouldSmoothFonts(context, false);
  // Android's y goes down, CoreGraphics' and the page's up.
  CGContextTranslateCTM(context, 0, bitmap.height());
  CGContextScaleCTM(context, 1, -1);
  CGContextClipToRect(context, CGRectMake(left, top, right - left, bottom - top));
  CGContextConcatCTM(context, CGAffineTransformMake(m[SkMatrix::kAScaleX], m[SkMatrix::kASkewY], m[SkMatrix::kASkewX],
                                                    m[SkMatrix::kAScaleY], m[SkMatrix::kATransX], m[SkMatrix::kATransY]));
  CGContextTranslateCTM(context, 0, page.size.height);
  CGContextScaleCTM(context, 1, -1);
  CGRect whole = CGRectMake(0, 0, page.size.width, page.size.height);
  CGContextClipToRect(context, whole);
  CGContextConcatCTM(context, CGPDFPageGetDrawingTransform(page.page, kCGPDFCropBox, whole, 0, true));
  CGContextDrawPDFPage(context, page.page);
  CGContextRelease(context);
  bitmap.notifyPixelsChanged();
}

const JNINativeMethod kMethods[] = {
    {"nativeCreate", "(IJ)J", reinterpret_cast<void*>(Open)},
    {"nativeClose", "(J)V", reinterpret_cast<void*>(Close)},
    {"nativeGetPageCount", "(J)I", reinterpret_cast<void*>(PageCount)},
    {"nativeScaleForPrinting", "(J)Z", reinterpret_cast<void*>(ScaleForPrinting)},
    {"nativeRenderPage", "(JJJIIIIJI)V", reinterpret_cast<void*>(RenderPage)},
    {"nativeOpenPageAndGetSize", "(JILandroid/graphics/Point;)J", reinterpret_cast<void*>(OpenPage)},
    {"nativeClosePage", "(J)V", reinterpret_cast<void*>(ClosePage)},
};

}  // namespace

int register_android_graphics_pdf_PdfRenderer(JNIEnv* env) {
  jclass renderer = env->FindClass("android/graphics/pdf/PdfRenderer");
  int result = env->RegisterNatives(renderer, kMethods, sizeof(kMethods) / sizeof(kMethods[0]));
  jclass point = env->FindClass("android/graphics/Point");
  gPoint.x = env->GetFieldID(point, "x", "I");
  gPoint.y = env->GetFieldID(point, "y", "I");
  env->DeleteLocalRef(point);
  env->DeleteLocalRef(renderer);
  return result;
}

}  // namespace android
