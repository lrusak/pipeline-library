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

/** The build time and the wait, for a Slack message. */
String slack() {
  Map t = times()
  return "${duration(t.built)} (waited ${duration(t.waited)})".toString()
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

/**
 * Logs and publishes the platforms' time in the queue and building, in the order of `names`: `runs`
 * has each platform's result, queued and built.
 */
void publish(List names, Map runs) {
  List rows = names.findAll { runs[it] }
  if (!rows) {
    return
  }
  Map own = times()
  String title = "This run ${text(own)}"
  echo title + '\n' + rows.collect { String.format('%-28s %10s %10s  %s', it, duration(runs[it].queued ?: 0),
      duration(runs[it].built ?: 0), runs[it].result) }.join('\n')
  manager.createSummary('clock.png').appendText(table(title, rows, runs), false)
}

@NonCPS
String table(String title, List rows, Map runs) {
  String body = rows.collect { name ->
    "<tr><td>${name}</td><td align=\"right\">${duration(runs[name].queued ?: 0)}</td>" +
        "<td align=\"right\">${duration(runs[name].built ?: 0)}</td><td>${runs[name].result}</td></tr>"
  }.join()
  return "<b>${title}</b><table><tr><th align=\"left\">Platform</th><th>Queued</th><th>Built</th>" +
      "<th align=\"left\">Result</th></tr>${body}</table>".toString()
}
