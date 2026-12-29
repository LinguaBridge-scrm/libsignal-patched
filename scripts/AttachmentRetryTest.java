// SPDX-License-Identifier: AGPL-3.0-only
// 附件补丁（signal-cli-patches/signal-cli-*.patch）的测试：用运行时里真实的 AttachmentHelper、AttachmentStore 和 downloadAttachment 命令，
// 只把“从 CDN 取文件”换成假的，不联网、不需要账号。
// 用法：java -cp "<运行时>/lib/*:<本类所在目录>" AttachmentRetryTest（原生库参数同 signal-cli）
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.asamk.signal.commands.Commands;
import org.asamk.signal.commands.JsonRpcLocalCommand;
import org.asamk.signal.manager.Manager;
import org.asamk.signal.manager.helper.AttachmentHelper;
import org.asamk.signal.manager.helper.Context;
import org.asamk.signal.manager.storage.AttachmentStore;
import org.asamk.signal.output.JsonWriter;
import org.signal.network.exceptions.NonSuccessfulResponseCodeException;
import org.signal.network.exceptions.PushNetworkException;
import org.whispersystems.signalservice.api.SignalServiceMessageReceiver;
import org.whispersystems.signalservice.api.crypto.AttachmentCipherInputStream;
import org.whispersystems.signalservice.api.messages.SignalServiceAttachmentPointer;
import org.whispersystems.signalservice.api.messages.SignalServiceAttachmentRemoteId;

public class AttachmentRetryTest {
  static final byte[] CONTENT = "the picture".getBytes(StandardCharsets.UTF_8);
  static final byte[] KEY = new byte[64];
  static final byte[] DIGEST = new byte[32];

  /** What the CDN does with the next request; null: it delivers. */
  static IOException next;
  static SignalServiceAttachmentPointer asked;

  static final class Receiver extends SignalServiceMessageReceiver {
    Receiver() { super(null); }

    @Override
    public InputStream retrieveAttachment(SignalServiceAttachmentPointer pointer, File file, long max,
        AttachmentCipherInputStream.IntegrityCheck check) throws IOException {
      asked = pointer;
      if (next != null) throw next;
      return new ByteArrayInputStream(CONTENT);
    }
  }

  static void check(boolean ok, String what) {
    if (!ok) throw new AssertionError(what);
    System.out.println("ok: " + what);
  }

  static SignalServiceAttachmentPointer pointer(int cdn, String key, String fileName) {
    return new SignalServiceAttachmentPointer(cdn, SignalServiceAttachmentRemoteId.from(key, cdn), "image/jpeg", KEY, Optional.of(CONTENT.length),
        Optional.empty(), 640, 480, Optional.of(DIGEST), Optional.empty(), 0, Optional.ofNullable(fileName), false, false, false,
        Optional.empty(), Optional.empty(), 1700000000000L, (UUID) null);
  }

  static AttachmentHelper helper(AttachmentStore store) throws Exception {
    Class<?> deps = Class.forName("org.asamk.signal.manager.internal.SignalDependencies");
    Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
    Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
    theUnsafe.setAccessible(true);
    Object dependencies = unsafeClass.getMethod("allocateInstance", Class.class).invoke(theUnsafe.get(null), deps);
    Field receiver = deps.getDeclaredField("messageReceiver");
    receiver.setAccessible(true);
    receiver.set(dependencies, new Receiver());
    Constructor<?> c = Context.class.getConstructors()[0];
    Object[] args = Arrays.stream(c.getParameterTypes())
        .map(t -> t == deps ? dependencies : t == AttachmentStore.class ? store : null).toArray();
    return new AttachmentHelper((Context) c.newInstance(args));
  }

  /** The command as the JSON-RPC dispatcher calls it. */
  @SuppressWarnings("unchecked")
  static Map<String, String> command(AttachmentHelper helper, String id) throws Exception {
    Manager m = (Manager) Proxy.newProxyInstance(Manager.class.getClassLoader(), new Class<?>[] {Manager.class}, (p, method, a) -> {
      if (!method.getName().equals("retrieveAttachment")) throw new UnsupportedOperationException(method.getName());
      return helper.retrieveAttachment((String) a[0]).getStream();
    });
    Map<String, String> result = new HashMap<>();
    JsonWriter writer = o -> result.putAll((Map<String, String>) o);
    ((JsonRpcLocalCommand) Commands.getCommand("downloadAttachment")).handleCommand(Map.of("id", id), m, writer);
    return result;
  }

  public static void main(String[] argv) throws Exception {
    Path dir = Files.createTempDirectory("attachment-retry");
    try {
      AttachmentStore store = new AttachmentStore(dir.toFile());
      AttachmentHelper helper = helper(store);

      SignalServiceAttachmentPointer a = pointer(3, "abc_DEF-123", "photo.jpg");
      String id = helper.getAttachmentFile(a).getName();
      check(id.equals("abc_DEF-123.jpg"), "the id stays what it was for an ordinary name");
      Path file = dir.resolve(id);
      Path kept = dir.resolve(id + ".pointer");

      next = new PushNetworkException("reset");
      helper.downloadAttachment(a);
      check(!Files.exists(file) && Files.isRegularFile(kept), "a failed download leaves its pointer");
      check(command(helper, id).equals(Map.of("status", "failed", "reason", "PushNetworkException")), "still failing: failed");
      next = new NonSuccessfulResponseCodeException(503, "Response: x");
      check(command(helper, id).equals(Map.of("status", "failed", "reason", "NonSuccessfulResponseCodeException 503")), "a server error: failed");
      next = new NonSuccessfulResponseCodeException(403, "Response: x");
      check(command(helper, id).get("status").equals("failed") && Files.exists(kept), "403 of a current CDN: may work later");

      next = null;
      asked = null;
      check(command(helper, id).equals(Map.of("status", "ok")), "it comes down later");
      check(Arrays.equals(Files.readAllBytes(file), CONTENT) && !Files.exists(kept), "the file is there, the pointer gone");
      check(asked.getCdnNumber() == 3 && asked.getRemoteId().toString().equals("abc_DEF-123") && Arrays.equals(asked.getKey(), KEY)
          && Arrays.equals(asked.getDigest().get(), DIGEST) && asked.getSize().get() == CONTENT.length, "the pointer is complete");
      asked = null;
      check(command(helper, id).equals(Map.of("status", "ok")) && asked == null, "a file that is there is not downloaded again");

      next = new NonSuccessfulResponseCodeException(404, "Response: x");
      SignalServiceAttachmentPointer b = pointer(2, "old", null);
      helper.downloadAttachment(b);
      String oldId = helper.getAttachmentFile(b).getName();
      check(command(helper, oldId).equals(Map.of("status", "gone")), "404: gone");
      check(!Files.exists(dir.resolve(oldId + ".pointer")), "its pointer goes too");
      check(command(helper, oldId).equals(Map.of("status", "unknown")), "no pointer: unknown");
      next = new NonSuccessfulResponseCodeException(403, "Response: x");
      SignalServiceAttachmentPointer c = pointer(0, "1234567", null);
      helper.downloadAttachment(c);
      check(command(helper, helper.getAttachmentFile(c).getName()).equals(Map.of("status", "gone")), "403 of the oldest CDN: gone");

      next = null;
      for (String name : List.of("Photo at 10.20.30 PM", "图.图片", "x.a/b", "x.j?g", "x.", "x." + "e".repeat(40))) {
        SignalServiceAttachmentPointer odd = pointer(3, "odd" + name.hashCode(), name);
        String oddId = helper.getAttachmentFile(odd).getName();
        helper.downloadAttachment(odd);
        check(oddId.matches("[A-Za-z0-9_-]+(\\.[A-Za-z0-9]{1,16})?") && Files.isRegularFile(dir.resolve(oddId)), "usable id for " + name);
      }
      try (var left = Files.list(dir)) {
        check(left.noneMatch(p -> p.toString().endsWith(".tmp") || p.toString().endsWith(".pointer")), "nothing left behind");
      }
      System.out.println("attachment retry OK");
      System.exit(0);
    } finally {
      try (var files = Files.list(dir)) { for (Path p : files.toList()) Files.delete(p); }
      Files.delete(dir);
    }
  }
}
