import com.teyvat.companion.core.agent.*;
import com.teyvat.companion.core.shizuku.*;
import java.nio.file.*;
import java.util.*;
public class ReviewReplay {
  public static void main(String[] args) throws Exception {
    var policy=JevTraversalPolicy.Companion.fromJson(Files.readString(Path.of("app/src/main/assets/models/jev_traversal_policy.json")));
    var viewer=new ReplayEnvironment(policy);
    var x=new float[64];x[20]=1;x[21]=1;x[17]=0.7f;x[9]=0.7f;x[47]=.7f;
    var out=policy.decide(x);
    int m=out.getMode().ordinal();
    String row="{\"s\":"+Arrays.toString(x)+",\"s2\":"+Arrays.toString(x)+",\"m\":"+m+",\"r\":0,\"ly\":-0.8,\"rx\":0,\"ts\":1,\"ts2\":2,\"d\":0}";
    System.out.println("Actual mode="+out.getMode()+" m="+m);
    System.out.println("logger m="+viewer.evaluateLines(List.of(row),"m",1).getModeAgreementRate());
    System.out.println("raw_mode="+viewer.evaluateLines(List.of(row.replace("\"m\"","\"raw_mode\"")),"raw",1).getModeAgreementRate());
  }
}
