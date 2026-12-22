// libelfonloadfails.so: its JNI_OnLoad says it could not start.
#include <jni.h>

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) { return JNI_ERR; }
