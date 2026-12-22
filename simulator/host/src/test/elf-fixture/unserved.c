// libelfunserved.so: needs platform APIs the ELF loader does not serve (graphics and audio).
#include <GLES2/gl2.h>
#include <aaudio/AAudio.h>
#include <jni.h>

int fixture_unserved(void) {
  AAudioStreamBuilder *builder;
  glClear(GL_COLOR_BUFFER_BIT);
  return AAudio_createStreamBuilder(&builder);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
  *(volatile int *)0 = 0;  // never reached: the library is refused before any of it runs
  return JNI_VERSION_1_6;
}
