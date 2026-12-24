// andropkg: bionic's availability macros (its sys/cdefs.h), which the NDK headers use and
// Darwin doesn't have.
#pragma once
#ifndef __INTRODUCED_IN
#define __INTRODUCED_IN(api)
#endif
#ifndef __DEPRECATED_IN
#define __DEPRECATED_IN(api, ...)
#endif
#ifndef __REMOVED_IN
#define __REMOVED_IN(api, ...)
#endif
