// libelfcalledback.so: needs libelfcallsback.so, which calls it back.
extern int fixture_call_back(void);
int fixture_caller_value(void) { return 42; }
int fixture_called_back(void) { return fixture_call_back(); }
