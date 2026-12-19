package test.doctor;
import org.bukkit.plugin.java.JavaPlugin;
public class Probe extends JavaPlugin {
 public void onEnable(){
   getServer().getScheduler().runTaskLater(this,()->getLogger().warning("Synthetic warning <script>test</script>"),40);
   final Runnable test=()->{throw new IllegalStateException("Synthetic failure for diagnostic acceptance test");};
   getServer().getScheduler().runTaskLater(this,test,60);
   getServer().getScheduler().runTaskLater(this,test,80);
 }
}
