import java.io.*;
import java.util.*;
import app.freerouting.board.*;
import app.freerouting.designforms.specctra.DsnFile;
import app.freerouting.interactive.BoardHandlingHeadless;

public class CheckRouting {
  static String nets(Item i, BasicBoard b) {
    StringJoiner s=new StringJoiner("+");
    for(int k=0;k<i.net_count();k++)s.add(b.rules.nets.get(i.get_net_no(k)).name);
    return s.length()==0?"NO_NET":s.toString();
  }
  public static void main(String[] args)throws Exception {
    var h=new BoardHandlingHeadless(Locale.ENGLISH,false,.1f);
    try(var in=new FileInputStream(args[0])) {
      var result=DsnFile.read(in,h,new BoardObserverAdaptor(),new ItemIdNoGenerator(),TestLevel.RELEASE_VERSION);
      if(!result.toString().equals("OK"))throw new IllegalStateException("DSN read: "+result);
    }
    var b=h.get_routing_board();
    if(b.get_pins().size()<206||b.rules.nets.max_net_no()<55)throw new IllegalStateException("Incomplete DSN input");
    var keys=new HashSet<String>();
    try(var out=new PrintWriter(args[1])) {
      out.println("net1\tnet2\tlayer\tx_mm\ty_mm\tactual_mm\trequired_mm\titem1\titem2");
      for(var i:b.get_items())for(var v:i.clearance_violations()) {
        var a=v.first_item;var c=v.second_item;
        String key=Math.min(a.get_id_no(),c.get_id_no())+":"+Math.max(a.get_id_no(),c.get_id_no())+":"+v.layer;
        if(!keys.add(key))continue;
        var p=b.communication.coordinate_transform.board_to_dsn(v.shape.centre_of_gravity());
        double actual=b.communication.coordinate_transform.board_to_dsn(v.actual_clearance)*.0254;
        double expected=b.communication.coordinate_transform.board_to_dsn(v.expected_clearance)*.0254;
        out.printf(Locale.ROOT,"%s\t%s\t%d\t%.5f\t%.5f\t%.5f\t%.5f\t%s\t%s%n",nets(a,b),nets(c,b),v.layer,p[0]*.0254,100-p[1]*.0254,actual,expected,a.getClass().getSimpleName()+":"+a.get_id_no(),c.getClass().getSimpleName()+":"+c.get_id_no());
      }
    }
    int unconnected=0;
    for(int n=1;n<=b.rules.nets.max_net_no();n++) {
      var net=b.rules.nets.get(n);if(net==null||net.name.equals("GND"))continue;
      // Normal contacts require exact trace endpoints; copper contacts include real T-junction overlap after export rounding.
      var remaining=new HashSet<Item>();for(var item:b.get_items())if(item.contains_net(n))remaining.add(item);
      int groups=0;while(!remaining.isEmpty()){groups++;var queue=new ArrayDeque<Item>();var first=remaining.iterator().next();remaining.remove(first);queue.add(first);while(!queue.isEmpty()){var item=queue.remove();for(var contact:item.get_all_contacts())if(contact.contains_net(n)&&remaining.remove(contact))queue.add(contact);}}
      if(groups>1){System.out.println("UNCONNECTED "+net.name+" "+groups);unconnected+=groups-1;}
    }
    System.out.println("CHECK pins="+b.get_pins().size()+" clearance="+keys.size()+" unconnected="+unconnected);
  }
}
