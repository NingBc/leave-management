package com.leave.system.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Data
@Component
@ConfigurationProperties(prefix = "dingtalk")
public class DingTalkConfig {
    private String appKey;
    private String appSecret;
    private int syncLookbackDays = 7; // Default to 10 days

    /**
     * 年假通知总开关, 默认关。关闭时只在日志里演练 (打印会发给谁、发什么), 不真正调用钉钉。
     */
    private boolean notifyEnabled = false;

    /**
     * 通知白名单 (钉钉 userid, 逗号分隔)。非空时只给名单里的人发, 用于上线前给自己试发。
     */
    private List<String> notifyTestUserids = new ArrayList<>();

    /**
     * 通知卡片上「查看年假」按钮打开的地址, 填 H5 应用的首页地址 (员工在钉钉里点开年假系统用的那个)。
     * 为空则发不带按钮的 Markdown 消息。
     */
    private String notifyLink = "";

    /** 通知卡片上按钮的文字, 留空按「查看年假」 */
    private String notifyLinkTitle = "查看年假";

    public String getNotifyLinkTitle() {
        return notifyLinkTitle;
    }

    public void setNotifyLinkTitle(String notifyLinkTitle) {
        this.notifyLinkTitle = notifyLinkTitle == null || notifyLinkTitle.isBlank() ? "查看年假"
                : notifyLinkTitle.trim();
    }

    public String getNotifyLink() {
        return notifyLink;
    }

    public void setNotifyLink(String notifyLink) {
        this.notifyLink = notifyLink == null ? "" : notifyLink.trim();
    }

    public boolean isNotifyEnabled() {
        return notifyEnabled;
    }

    public void setNotifyEnabled(boolean notifyEnabled) {
        this.notifyEnabled = notifyEnabled;
    }

    public List<String> getNotifyTestUserids() {
        return notifyTestUserids;
    }

    public void setNotifyTestUserids(List<String> notifyTestUserids) {
        this.notifyTestUserids = notifyTestUserids == null ? new ArrayList<>() : notifyTestUserids;
    }

    public String getAppKey() {
        return appKey;
    }

    public void setAppKey(String appKey) {
        this.appKey = appKey;
    }

    public String getAppSecret() {
        return appSecret;
    }

    public void setAppSecret(String appSecret) {
        this.appSecret = appSecret;
    }

    public int getSyncLookbackDays() {
        return syncLookbackDays;
    }

    public void setSyncLookbackDays(int syncLookbackDays) {
        this.syncLookbackDays = syncLookbackDays;
    }
}
