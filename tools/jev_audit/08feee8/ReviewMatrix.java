import com.teyvat.companion.core.agent.*;
import com.teyvat.companion.core.shizuku.JevTraversalPolicy;
import java.nio.file.*;
import java.util.*;
public class ReviewMatrix {
  public static void main(String[] args) throws Exception {
    var policy=JevTraversalPolicy.Companion.fromJson(Files.readString(Path.of("app/src/main/assets/models/jev_traversal_policy.json")));
    System.out.println("scenario,seed,name,result,count,steps,override,return,collisions");
    for (var preset : LabScenarioPreset.values()){
      var config=AnomalyInjectionConfig.Companion.forPreset(preset);
      var variants=Arrays.asList(NavigationPolicyVariant.values());
      for(int seed=0;seed<=50;seed++){
        for(var row: AgentBenchmarkRunner.INSTANCE.runComparisonSuite(policy,preset,seed,config,variants)) {
          System.out.println(preset+","+seed+","+row.getVariant()+","+row.getOutcome()+","+row.getVerifiedCount()+","+row.getStepsExecuted()+","+row.getPolicyOverrideRate()+","+row.getEpisodeReturn()+","+row.getCollisionRate());
        }
      }
    }
  }
}
