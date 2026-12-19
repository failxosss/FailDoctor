package cz.failxos.faildoctor;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;

final class HistoryStore {
    private static final int MAGIC=0x46443132;
    private final Path file;
    HistoryStore(Path file){this.file=file;}
    synchronized List<FailDoctor.Issue> read(int max,int days)throws IOException {
        if(!Files.exists(file))return List.of();
        if(Files.size(file)>16_000_000)throw new IOException("History too large");
        Instant cutoff=Instant.now().minus(Duration.ofDays(days));
        try(var in=new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))){
            if(in.readInt()!=MAGIC)throw new IOException("Unknown history format");
            int count=in.readInt();if(count<0||count>1000)throw new IOException("Invalid history count");
            List<FailDoctor.Issue> result=new ArrayList<>();
            for(int i=0;i<count;i++){
                var item=new FailDoctor.Issue(in.readUTF(),in.readUTF(),in.readUTF(),in.readUTF(),in.readUTF(),in.readUTF(),in.readInt(),Instant.ofEpochMilli(in.readLong()),Instant.ofEpochMilli(in.readLong()));
                if(item.count()>0&&!item.last().isBefore(cutoff))result.add(item);
            }
            return List.copyOf(result.subList(Math.max(0,result.size()-max),result.size()));
        }
    }
    synchronized void write(List<FailDoctor.Issue> newestFirst)throws IOException{
        Files.createDirectories(file.getParent());
        Path tmp=Files.createTempFile(file.getParent(),"history-",".tmp");
        try{
            try(var out=new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))){
                out.writeInt(MAGIC);out.writeInt(newestFirst.size());
                for(int j=newestFirst.size()-1;j>=0;j--){
                    var i=newestFirst.get(j);out.writeUTF(i.plugin());out.writeUTF(i.type());out.writeUTF(i.location());out.writeUTF(i.message());out.writeUTF(i.advice());out.writeUTF(i.confidence());out.writeInt(i.count());out.writeLong(i.first().toEpochMilli());out.writeLong(i.last().toEpochMilli());
                }
            }
            try{Files.move(tmp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
            catch(AtomicMoveNotSupportedException e){Files.move(tmp,file,StandardCopyOption.REPLACE_EXISTING);}
        }finally{Files.deleteIfExists(tmp);}
    }
}
