/*
 * A pipeline run counts the wait for a throttle slot and for an agent as run time, which a freestyle
 * job's queue time wasn't. `started` marks where the work begins, and the rest tells the wait and the
 * build apart.
 */

/** Marks the start of the work, once the run has its throttle slot and its agent. */
void started() {
  env.WORK_STARTED = System.currentTimeMillis().toString()
}

/** The wait before `started` and the build since, in milliseconds. */
Map times() {
  long current = System.currentTimeMillis()
  long start = currentBuild.startTimeInMillis
  boolean began = env.WORK_STARTED as boolean
  long work = began ? env.WORK_STARTED as long : current
  return [waited: work - start, built: current - work, began: began]
}

/** Describes the run by its wait and its build time. */
void describe() {
  currentBuild.description = text(times())
}

@NonCPS
String text(Map t) {
  return t.began ? "waited ${duration(t.waited)}, built in ${duration(t.built)}".toString()
      : "waited ${duration(t.waited)}, never started".toString()
}

@NonCPS
String duration(long ms) {
  long total = Math.round(ms / 1000.0d)
  long h = total.intdiv(3600)
  long m = (total % 3600).intdiv(60)
  long s = total % 60
  return h ? "${h}h ${m}m".toString() : m ? "${m}m ${s}s".toString() : "${s}s".toString()
}
