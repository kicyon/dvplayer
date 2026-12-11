// 空编译单元：SwiftPM 只有见到源码才会为 C 目标产出 .o。
// 这个目标只提供 libmpv 的头文件转发（mpv_bridge.h），链接靠 -lmpv。
#include "include/mpv_bridge.h"
