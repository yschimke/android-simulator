// libelfneedsunserved.so: serves itself, but needs libelfunserved.so.
extern int fixture_unserved(void);
int fixture_needs_unserved(void) { return fixture_unserved(); }
