package com.google.mlkit.vision.documentscanner;

import android.net.Uri;
import java.util.List;

/**
 * Test-only mirror of abstract {@code GmsDocumentScanningResult} with concrete AutoValue-style
 * package-private subclasses storing and returning real fields (matching the real ML Kit AAR).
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
  private final List<Page> pages;
  private final Pdf pdf;

  AutoValue_GmsDocumentScanningResult(List<Page> pages, Pdf pdf) {
    this.pages = pages;
    this.pdf = pdf;
  }

  @Override
  public List<Page> getPages() {
    return pages;
  }

  @Override
  public Pdf getPdf() {
    return pdf;
  }
}

final class AutoValue_GmsDocumentScanningResult_Page extends GmsDocumentScanningResult.Page {
  private final Uri imageUri;

  AutoValue_GmsDocumentScanningResult_Page(Uri imageUri) {
    this.imageUri = imageUri;
  }

  @Override
  public Uri getImageUri() {
    return imageUri;
  }
}

final class AutoValue_GmsDocumentScanningResult_Pdf extends GmsDocumentScanningResult.Pdf {
  private final Uri uri;
  private final int pageCount;

  AutoValue_GmsDocumentScanningResult_Pdf(Uri uri, int pageCount) {
    this.uri = uri;
    this.pageCount = pageCount;
  }

  @Override
  public Uri getUri() {
    return uri;
  }

  @Override
  public int getPageCount() {
    return pageCount;
  }
}
