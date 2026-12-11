// 空编译单元：SwiftPM 只有见到源码才会为 C 目标产出 .o。
// 这个目标只提供头文件（dvcore.h），没有任何实现——
// 实现在 core/target/release/libdvplayer_media.dylib 里，由 linkerSettings 链接。
#include "include/dvcore.h"
