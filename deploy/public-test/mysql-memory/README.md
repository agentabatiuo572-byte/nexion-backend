# 共享 TEST MySQL 内存采样

仅供共享 TEST 主机使用。定时器每 30 秒在容器外运行一次，读取 uvel-dev-mysql-1 的 Docker 状态、cgroup v2、mysqld 的 smaps 和 MySQL performance_schema 汇总。无需 docker exec、建表或重启数据库。MySQL 客户端使用容器现有连接配置，密码仅在进程内传递。数据库查询限定只读，采样连接本身会计入连接数和活跃线程数。

## 安装及核对

只在确认主机、同名路径和现有服务归属后，从已核对的 TEST 版本目录安装。需要 Python 3.8 或更高版本、Docker 和宿主机 MySQL 客户端。

```sh
sudo install -d -m 0755 /usr/local/lib/uvel-mysql-memory
sudo install -m 0644 collect.py /usr/local/lib/uvel-mysql-memory/
sudo install -m 0644 uvel-mysql-memory.service uvel-mysql-memory.timer /etc/systemd/system/
sudo systemd-analyze verify /etc/systemd/system/uvel-mysql-memory.service /etc/systemd/system/uvel-mysql-memory.timer
sudo systemctl daemon-reload
sudo systemctl enable --now uvel-mysql-memory.timer
sudo systemctl list-timers --no-pager uvel-mysql-memory.timer
sudo tail -n 3 /var/log/uvel-mysql-memory/samples.jsonl
```

日志目录 0700，样本文件 0600。每个文件上限 16 MiB，轮换保留四份旧文件和当前文件，共不超过约 80 MiB。时间为 UTC，内存按字节记录，buffer_pool_data_pages 为页数。按容器 ID、启动时间和重启计数区分运行周期。计数器只在同一周期内取差，connections 包含采样连接。arena_64m 指对齐映射的形态，不能直接解释为碎片大小。文件缓存和匿名内存应分开观察。

任一采集阶段失败会保存已有数据和错误类型，单次任务报告失败。查看 journalctl -u uvel-mysql-memory.service 和样本中的 error 字段。定时器下一周期重新定位容器和进程，无需人工重启。不会自动修改数据库或限额。

## 停用

执行 `sudo systemctl disable --now uvel-mysql-memory.timer`，再执行 `sudo systemctl stop uvel-mysql-memory.service`。如需卸载，仅移除本次安装的两个单元和 collect.py，执行 `sudo systemctl daemon-reload`，保留采样日志。
