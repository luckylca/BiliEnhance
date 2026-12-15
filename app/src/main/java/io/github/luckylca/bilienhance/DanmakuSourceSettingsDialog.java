package io.github.luckylca.bilienhance;

import android.app.AlertDialog;
import android.content.Context;
import android.os.Bundle;
import android.text.InputType;
import android.view.WindowManager;
import android.widget.*;
import io.github.luckylca.bilienhance.data.catalog.CatalogProvider;

/** Module-only credential editor; the provider never returns a saved secret. */
final class DanmakuSourceSettingsDialog {
    private DanmakuSourceSettingsDialog(){ }
    static Bundle settings(Context context,Bundle values){
        Bundle result=context.getContentResolver().call(CatalogProvider.CONTENT_URI,"danmakuSettings",null,values);
        if(result==null||!result.getBoolean("ok"))throw new IllegalStateException("settings unavailable");
        return result;
    }
    static String summary(Context context){
        try{Bundle state=settings(context,null);return "Animeko 已启用 · 弹弹play "+(!state.getBoolean("configured")?"未配置"
                :state.getBoolean("enabled")?"已启用":"已停用");}
        catch(RuntimeException unavailable){return "弹幕源设置暂时不可用";}
    }
    static void show(Context context,Runnable changed){
        final Bundle state;
        try{state=settings(context,null);}catch(RuntimeException failed){Toast.makeText(context,"暂时无法读取弹幕源设置",Toast.LENGTH_LONG).show();return;}
        int pad=(int)(20*context.getResources().getDisplayMetrics().density);
        LinearLayout form=new LinearLayout(context);form.setOrientation(LinearLayout.VERTICAL);form.setPadding(pad,pad,pad,pad);
        TextView note=new TextView(context);note.setText("Animeko 弹幕保持启用。弹弹play 可补充自身及关联弹幕，需要为本应用申请的 AppId 和 AppSecret。");form.addView(note);
        CheckBox enabled=new CheckBox(context);enabled.setText("启用弹弹play");enabled.setChecked(state.getBoolean("enabled"));form.addView(enabled);
        EditText id=new EditText(context);id.setHint("AppId");id.setSingleLine(true);id.setText(state.getString("app_id",""));
        id.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);form.addView(id);
        EditText secret=new EditText(context);secret.setSingleLine(true);secret.setHint(state.getBoolean("configured")?"AppSecret（已保存，留空保留）":"AppSecret");
        secret.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);form.addView(secret);
        TextView result=new TextView(context);result.setText("密钥只保存于模块私有目录。保存后退出并重新打开 B 站，重新加载弹幕。");form.addView(result);
        AlertDialog dialog=new AlertDialog.Builder(context).setTitle("弹幕源").setView(form)
                .setNegativeButton("取消",null).setNeutralButton("移除配置",(d,w)->{
                    Bundle values=new Bundle();values.putBoolean("save",true);values.putBoolean("clear",true);values.putString("app_id","");
                    try{settings(context,values);changed.run();}catch(RuntimeException error){Toast.makeText(context,"保存失败",Toast.LENGTH_LONG).show();}
                }).setPositiveButton("保存",null).create();
        dialog.setOnShowListener(ignored->dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view->{
            Bundle values=new Bundle();values.putBoolean("save",true);values.putBoolean("enabled",enabled.isChecked());
            values.putString("app_id",id.getText().toString().trim());values.putString("secret",secret.getText().toString().trim());
            try{settings(context,values);secret.setText("");dialog.dismiss();changed.run();
                Toast.makeText(context,"已保存，请退出并重新打开 B 站",Toast.LENGTH_LONG).show();}
            catch(RuntimeException error){result.setText("未保存：启用时需要有效的 AppId 和 AppSecret。变更 AppId 时请同时填写 Secret。");}
        }));
        dialog.show();dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }
}
