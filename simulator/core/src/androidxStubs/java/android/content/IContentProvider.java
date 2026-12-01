package android.content;

/**
 * Compile-only stand-in for the hidden {@code android.content.IContentProvider}, which the public
 * {@code android.jar} leaves out: {@code android.test.mock.MockContentResolver} overrides {@code
 * ContentResolver}'s hidden provider methods, which return and take it. The platform's own
 * interface is the one used at run time.
 */
public interface IContentProvider {}
