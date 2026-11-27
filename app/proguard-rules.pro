# core_rpc.cpp calls these methods by their JVM name and descriptor.
-keepclassmembers class org.concord.android.CoreRpc {
    boolean receiveFrame(byte[]);
    void sessionEnded();
}
-keepclassmembers class org.concord.android.CoreRpcPlatform {
    boolean protect(int);
    int resolveUid(int, java.lang.String, java.lang.String);
    byte[] resolvePackage(int);
}
