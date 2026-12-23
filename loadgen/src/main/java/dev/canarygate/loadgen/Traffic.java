package dev.canarygate.loadgen;

import java.util.List;

/** A source of steady traffic whose requests can be collected as it runs. */
public interface Traffic extends AutoCloseable {

  void start();

  /** Samples recorded since the last call, removed from the source. */
  List<Sample> drain();

  /** Stops sending and waits briefly for requests already on the wire. */
  void stop();

  @Override
  void close();
}
