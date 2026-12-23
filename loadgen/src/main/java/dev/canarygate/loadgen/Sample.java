package dev.canarygate.loadgen;

/**
 * One request as the client saw it.
 *
 * @param epochMillis when the request was due to be sent (open loop: the schedule, not when a slow
 *     client got around to it)
 * @param status HTTP status; 0 if no response arrived; -1 if the client was saturated and did not
 *     send
 * @param latencyMillis time from sending to the end of the response, 0 if none
 * @param revision value of the {@code X-Revision} response header, empty if absent
 * @param error empty on success of the transport, else a short reason
 */
public record Sample(
    long epochMillis, int status, long latencyMillis, String revision, String error) {

  public static final String CSV_HEADER = "epoch_ms,status,latency_ms,revision,error";

  public boolean isServerError() {
    return status >= 500 && status <= 599;
  }

  public String toCsv() {
    return epochMillis + "," + status + "," + latencyMillis + "," + revision + "," + error;
  }

  public static Sample fromCsv(String line) {
    String[] f = line.split(",", -1);
    if (f.length != 5) {
      throw new IllegalArgumentException("bad sample line: " + line);
    }
    return new Sample(
        Long.parseLong(f[0]), Integer.parseInt(f[1]), Long.parseLong(f[2]), f[3], f[4]);
  }
}
