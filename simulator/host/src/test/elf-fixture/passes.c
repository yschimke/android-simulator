// Part of libelfcxx.so: a C function with a cleanup, whose personality is the compiler's and asks Android's
// libc about the frame, on the way of a C++ exception (cxx.cc), whose unwinder is another.
static int passed;
static void pass(int* value) { passed += *value; }

int through_c(void (*fn)(int), int value) {
  int one __attribute__((cleanup(pass))) = 1;
  fn(value);
  return passed;
}
