package com.scalar.dl.tools.common;

/**
 * Thrown by the record handler of a verify command to stop the scan once it has found something
 * that still needs finalization.
 *
 * <p>It is a stop signal, not a failure: the command reports the detection as {@link
 * VerificationResult#FAILED}. The caller of the scan must take the verdict from the handler, not
 * from this exception, because the scan can also end with the failure of another scan worker.
 */
public final class VerificationStoppedException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public VerificationStoppedException(String message) {
    super(message);
  }
}
