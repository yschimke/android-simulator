// libelfcallsback.so: calls a function of the library that needs it, which it does not itself name.
extern int fixture_caller_value(void);
int fixture_call_back(void) { return fixture_caller_value(); }
