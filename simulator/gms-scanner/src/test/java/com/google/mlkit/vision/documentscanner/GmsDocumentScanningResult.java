package com.google.mlkit.vision.documentscanner;

import android.net.Uri;
import java.util.List;

/**
 * Test-only mirror of abstract {@code GmsDocumentScanningResult} (with concrete AutoValue-style
 * package-private subclasses matching the real ML Kit AAR).
 */
public abstract class GmsDocumentScanningResult {
  public GmsDocumentScanningResult() {}

  public abstract List<Page> getPages();

  public abstract Pdf getPdf();

  public abstract static class Page {
    public Page() {}

    public abstract Uri getImageUri();
  }

  public abstract static class Pdf {
    public Pdf() {}

    public abstract Uri getUri();

    public abstract int getPageCount();
  }
}

final class AutoValue_GmsDocumentScanningResult extends GmsDocumentScanningResult {
  AutoValue_GmsDocumentScanningResult(Object unused) {}

  @Override
  public List<Page> getPages() {
    return null;
  }

  @Override
  public Pdf getPdf() {
    return null;
  }
}

final class AutoValue_GmsDocumentScanningResult_Page extends GmsDocumentScanningResult.Page {
  AutoValue_GmsDocumentScanningResult_Page(Object unused) {}

  @Override
  public Uri getImageUri() {
    return null;
  }
}

final class AutoValue_GmsDocumentScanningResult_Pdf extends GmsDocumentScanningResult.Pdf {
  AutoValue_GmsDocumentScanningResult_Pdf(Object unused) {}

  @Override
  public Uri getUri() {
    return null;
  }

  @Override
  public int getPageCount() {
    return 0;
  }
}
