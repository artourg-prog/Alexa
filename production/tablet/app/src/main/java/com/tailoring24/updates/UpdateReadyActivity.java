package com.tailoring24.updates;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.widget.*;
/** Explicit notification tap: no automatic download or install. */
public final class UpdateReadyActivity extends Activity {
 public void onCreate(Bundle b){super.onCreate(b);UpdateAvailability.clearInstalled(this);setTitle("App updates");
  LinearLayout page=new LinearLayout(this);page.setOrientation(LinearLayout.VERTICAL);int pad=(int)(24*getResources().getDisplayMetrics().density);page.setPadding(pad,pad,pad,pad);
  TextView title=new TextView(this);title.setTextSize(22);title.setText(UpdateAvailability.label(this));page.addView(title);
  long code=UpdateAvailability.prefs(this).getLong("code",0);String version=UpdateAvailability.prefs(this).getString("version","");
  TextView status=new TextView(this);status.setTextSize(18);status.setText(code>UpdateAvailability.installed(this)?"Update available: "+version:"This update is already installed.");page.addView(status);
  String settings="";try{settings=getPackageManager().getApplicationInfo(getPackageName(),PackageManager.GET_META_DATA).metaData.getString("com.tailoring24.updates.SETTINGS","");}catch(Exception ignored){}
  final String target=settings;Button open=new Button(this);open.setText(target.isEmpty()?"Open app":"Open updates");page.addView(open);open.setOnClickListener(v->{Intent next=target.isEmpty()?getPackageManager().getLaunchIntentForPackage(getPackageName()):new Intent().setClassName(this,target).putExtra("settings_page","updates");if(next!=null)startActivity(next);finish();});
  Button close=new Button(this);close.setText("Later");page.addView(close);close.setOnClickListener(v->finish());setContentView(page);
 }
}
