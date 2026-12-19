package test.doctor;
import org.bukkit.plugin.java.JavaPlugin;
public class SlowProbe extends JavaPlugin {
 public void onEnable(){
   // Synthetic delay only on an isolated test server.
   getServer().getScheduler().runTaskLater(this,()->{
     try{Thread.sleep(1600);}catch(InterruptedException ex){Thread.currentThread().interrupt();}
   },30);
   getServer().getScheduler().runTaskLater(this,()->{
     for(int i=0;i<240;i++)getLogger().warning("Synthetic repeated warning");
   },80);
 }
}
