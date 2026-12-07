package com.yiyu.mergebot.check;

import com.yiyu.mergebot.check.SelfCheckReport.Result;
import com.yiyu.mergebot.support.WebhookDebugInfo;
import com.yiyu.mergebot.support.WebhookDebugStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import static com.yiyu.mergebot.check.SelfCheckReport.Result.fail;
import static com.yiyu.mergebot.check.SelfCheckReport.Result.pass;
import static com.yiyu.mergebot.check.SelfCheckReport.Result.warn;

/**
 * 第四组：服务自己跑在什么环境里——监听地址、JDK、配置文件来源、最近一次 Webhook。
 *
 * 这一组不测外部依赖，只回答「服务是不是按你以为的方式在跑」。
 * 最典型的事故是：改了源码里的 application.yml，服务器上那份没动，然后一直纳闷为什么不生效。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "mergebot.test-endpoints", havingValue = "true")
class RuntimeCheck {

    private final String serverPort;
    private final String serverAddress;
    private final WebhookDebugStore debugStore;

    RuntimeCheck(@Value("${server.port:8080}") String serverPort,
                 @Value("${server.address:}") String serverAddress,
                 WebhookDebugStore debugStore) {
        this.serverPort = serverPort;
        this.serverAddress = serverAddress;
        this.debugStore = debugStore;
    }

    List<Result> check() {
        List<Result> items = new ArrayList<>();

        // 01 监听地址。只听 127.0.0.1 时，云效从公网打不进来
        String addr = StringUtils.hasText(serverAddress) ? serverAddress : "0.0.0.0";
        if ("127.0.0.1".equals(serverAddress) || "localhost".equals(serverAddress)) {
            items.add(warn("服务监听地址", addr + ":" + serverPort
                            + "，只有本机能连。云效从公网打不进来（配了 Nginx 反代就是这样，正常）",
                    "如果没配 Nginx 反代而云效又打不进来，把 server.address 那行注释掉，重启"));
        } else {
            items.add(pass("服务监听地址", addr + ":" + serverPort + "（所有网卡）"));
        }

        // 02 JDK
        items.add(pass("运行环境", "Java " + System.getProperty("java.version")
                + " · " + System.getProperty("java.home")));

        // 03 用的是哪份配置文件。这是运维最容易搞混的一处：
        //    start.sh 用 --spring.config.additional-location 指向 jar 同级，
        //    所以改源码里的 yml 不生效。
        //    这里不能用当前工作目录判断 —— 脚本并没有 cd 到安装目录，
        //    从别处执行 start.sh 时工作目录是执行处，结论会正好反过来。
        items.add(configSourceResult());

        // 04 有没有真的收到过云效推送。没收到过，说明云效那边或网络还没通
        items.add(checkLastWebhook());

        // 05 排错接口本身的安全提醒。能跑到这里就说明开关一定是开的
        //    （这个类只在 mergebot.test-endpoints=true 时才会被创建），不用再判断
        items.add(warn("排错接口开关", "mergebot.test-endpoints 开着，/test/* 谁都能调（包括发消息）",
                "验收完改成 false 并重启。调的时候只用服务器本机 127.0.0.1，"
                        + "别用公网地址，免得把群 ID 和仓库列表暴露在外面"));

        return items;
    }

    private Result configSourceResult() {
        File location = codeLocation();
        // 部署时 location 就是 .../merge-bot.jar，父目录 = start.sh 里的 APP_HOME；
        // IDE 里是 target/classes，那里也有一份 application.yml，但那是构建产物，
        // 两种情况的说法必须分开，否则 IDE 里会被告知"start.sh 加载的就是这份"
        boolean deployed = location.isFile();
        File home = deployed ? location.getParentFile() : location;
        File beside = new File(home, "application.yml");

        if (deployed) {
            if (beside.isFile()) {
                return pass("配置文件来源", "用的是 " + beside.getAbsolutePath()
                        + "（和 jar 同级，start.sh 加载的就是这份）");
            }
            return fail("配置文件来源", home.getAbsolutePath() + " 下没有 application.yml，"
                            + "现在用的是打包进 jar 的那份，改外面的配置不会生效",
                    "把 application.yml 放到 " + home.getAbsolutePath() + "，和 jar 同级，再重启");
        }
        if (beside.isFile()) {
            return pass("配置文件来源", "IDE 里跑，用的是 " + beside.getAbsolutePath()
                    + "（打包部署后要改的是 jar 同级那份）");
        }
        return pass("配置文件来源", "IDE 里跑，用的是 src/main/resources/application.yml");
    }

    /**
     * 本类是从哪加载的：部署时是 jar 文件，IDE 里是 target/classes 目录。
     *
     * **优先看 java.class.path**。start.sh 用的是 `java -jar merge-bot.jar`，这时这个属性
     * 就是 jar 的完整路径，不受执行目录影响。
     *
     * 不能直接拿 CodeSource 转 File：Spring Boot 可执行 jar 里的类装在
     * `jar!/BOOT-INF/classes!/` 这个嵌套位置上，CodeSource 拿到的是 jar: 协议地址，
     * `new File(URI)` 会抛 `IllegalArgumentException: URI is not hierarchical`
     * （实测过），异常被下面接住后静默退回 user.dir —— 又回到"结论随执行目录漂移"，
     * 等于这次修复没生效，而且日志里看不出来。
     */
    private File codeLocation() {
        File fromClasspath = jarFromClasspath(System.getProperty("java.class.path", ""));
        if (fromClasspath != null) {
            return fromClasspath;
        }
        try {
            return new File(SelfCheckService.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
        } catch (Exception e) {
            log.debug("取自身加载位置失败，退回当前工作目录", e);
            return new File(System.getProperty("user.dir", "."));
        }
    }

    /**
     * 从 classpath 里认出"我们自己这个 jar"。
     *
     * 只有 classpath 恰好只有一项、且那一项是 jar 时才认 —— `java -jar x.jar` 就是这个形态。
     * IDE 或 `java -cp a:b:c` 启动时，classpath 里混着一堆依赖 jar，随便挑一个会把
     * 依赖所在的目录当成部署目录，结论错得更离谱。认不准就返回 null，让调用方走 CodeSource。
     */
    static File jarFromClasspath(String classpath) {
        if (!StringUtils.hasText(classpath)) {
            return null;
        }
        String[] entries = classpath.split(File.pathSeparator);
        if (entries.length != 1 || !entries[0].endsWith(".jar")) {
            return null;
        }
        File jar = new File(entries[0]);
        // 转绝对路径：启动脚本用的是绝对路径，但手敲 `java -jar merge-bot.jar` 时
        // classpath 里就是相对名，不转的话后面取父目录会取到 null
        return jar.isFile() ? jar.getAbsoluteFile() : null;
    }

    private Result checkLastWebhook() {
        WebhookDebugInfo latest = debugStore.latest();
        if (!StringUtils.hasText(latest.getReceivedAt())) {
            return warn("最近一次 Webhook", "服务启动以来还没收到过任何推送",
                    "走 Webhook 的话：① 云效 Webhook 的 URL 用公网地址，不能填 127.0.0.1；"
                            + "② 服务器端口要放行（安全组 + 本机防火墙）；"
                            + "③ 去云效投递记录点「测试」或「重试」，再看这个接口");
        }
        String time = latest.getReceivedAt();
        String note = latest.getResult() == null ? "" : latest.getResult();
        boolean tokenOk = latest.isTokenMatched();
        if (!tokenOk) {
            return fail("最近一次 Webhook", time + " 收到一条，但 Secret Token 不匹配",
                    "云效 Webhook 里填的 Secret Token 必须和 yunxiao.webhook-token 完全一致"
                            + "（前后空格也算不一致）");
        }
        if (note.startsWith("成功")) {
            return pass("最近一次 Webhook", time + " 收到并发送成功");
        }
        if (note.startsWith("忽略")) {
            return warn("最近一次 Webhook", time + " 收到了，但被忽略：" + note,
                    "通常是云效勾错了触发事件（只勾「合并请求事件」），"
                            + "或者云效点的是「测试」按钮（那是推送事件，被忽略才是对的）");
        }
        return fail("最近一次 Webhook", time + " 处理失败：" + note,
                "看返回里的原因；报文结构对不上时用 /test/last-webhook 看原文");
    }
}
