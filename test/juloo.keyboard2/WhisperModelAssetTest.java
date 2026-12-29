package juloo.keyboard2;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import org.junit.Test;
import static org.junit.Assert.*;

public class WhisperModelAssetTest
{
  private static final long MODEL_SIZE = 32152673L;
  private static final String MODEL_SHA256 =
    "818710568da3ca15689e31a743197b520007872ff9576237bda97bd1b469c3d7";

  private static File findModel()
  {
    File dir = new File(System.getProperty("user.dir"));
    while (dir != null)
    {
      File candidate = new File(dir, "assets/whisper-tiny.bin");
      if (candidate.isFile() || new File(dir, "build.gradle.kts").isFile())
        return candidate;
      dir = dir.getParentFile();
    }
    return new File("assets/whisper-tiny.bin");
  }

  private static String sha256(File file) throws Exception
  {
    MessageDigest md = MessageDigest.getInstance("SHA-256");
    byte[] buf = new byte[65536];
    try (InputStream in = new FileInputStream(file))
    {
      int n;
      while ((n = in.read(buf)) != -1)
        md.update(buf, 0, n);
    }
    StringBuilder sb = new StringBuilder();
    for (byte b : md.digest())
      sb.append(String.format("%02x", b));
    return sb.toString();
  }

  @Test
  public void modelAssetExistsWithExpectedSizeAndHash() throws Exception
  {
    File model = findModel();
    assertTrue("Missing model asset: " + model.getAbsolutePath(), model.isFile());
    assertEquals("Unexpected model size", MODEL_SIZE, model.length());
    assertEquals("Unexpected model SHA-256", MODEL_SHA256, sha256(model));
  }
}
