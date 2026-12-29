import java.io.*; import java.net.*; import java.util.*; import java.util.concurrent.*;
public class Relay {
  static final Map<String,C> users = new ConcurrentHashMap<>();
  static String password;
  static class C { DataOutputStream out; volatile C peer, ringing; String name, number;
    synchronized void send(String type, byte[] d) { try { out.writeUTF(type); out.writeInt(d.length); out.write(d); out.flush(); } catch (IOException e) {} }
    void say(String type, String s) { send(type, s.getBytes(java.nio.charset.StandardCharsets.UTF_8)); } }
  public static void main(String[] a) throws Exception {
    if (a.length < 1) { System.out.println("Usage: java Relay.java <password> [port]"); return; }
    password = a[0];
    ServerSocket ss = new ServerSocket(a.length > 1 ? Integer.parseInt(a[1]) : 25599);
    System.out.println("Relay running on port " + ss.getLocalPort());
    while (true) { Socket s = ss.accept(); new Thread(() -> handle(s)).start(); }
  }
  static void handle(Socket s) {
    C me = new C();
    try (s) {
      DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
      me.out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
      s.setSoTimeout(10000);
      if (!in.readUTF().equals(password)) return;
      me.name = in.readUTF(); me.number = in.readUTF(); s.setSoTimeout(0);
      synchronized (users) {
        if (users.containsKey(me.name.toLowerCase()) || (!me.number.isEmpty() && users.containsKey(me.number))) { me.say("INFO", "That name or number is already online."); return; }
        users.put(me.name.toLowerCase(), me); if (!me.number.isEmpty()) users.put(me.number, me);
      }
      me.say("INFO", "Phone connected.");
      while (true) {
        String type = in.readUTF(); int n = in.readInt(); if (n < 0 || n > 300000) return;
        byte[] d = in.readNBytes(n); if (d.length != n) return;
        synchronized (users) {
          switch (type) {
            case "CALL" -> { C t = users.get(new String(d, "UTF-8").toLowerCase());
              if (t == null || t == me) me.say("INFO", "They are not online.");
              else if (me.peer != null || t.peer != null || t.ringing != null) me.say("INFO", "Line busy.");
              else { t.ringing = me; t.say("RING", me.name); me.say("INFO", "Calling " + t.name + "..."); } }
            case "ACCEPT" -> { C c = me.ringing; me.ringing = null;
              if (c != null && c.peer == null && users.get(c.name.toLowerCase()) == c) { me.peer = c; c.peer = me; me.say("START", c.name); c.say("START", me.name); }
              else me.say("INFO", "No call to accept."); }
            case "HANGUP" -> end(me);
            default -> {}
          }
        }
        if (Set.of("FRAME","TEXT","AUDIO","LOC").contains(type)) { C p = me.peer; if (p != null) p.send(type, d); }
      }
    } catch (IOException e) {
    } finally {
      synchronized (users) { end(me); if (me.name != null) users.remove(me.name.toLowerCase(), me); if (me.number != null) users.remove(me.number, me);
        for (C c : users.values()) if (c.ringing == me) c.ringing = null; }
    }
  }
  static void end(C me) {
    if (me.ringing != null) { me.ringing.say("INFO", "Call declined."); me.ringing = null; }
    for (C c : users.values()) if (c.ringing == me) { c.ringing = null; c.say("INFO", "Missed call from " + me.name); }
    C p = me.peer; if (p != null) { p.peer = null; me.peer = null; p.say("END", ""); me.say("END", ""); }
  }
}
