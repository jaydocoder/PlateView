-- 请求编号号段序列：仅用于分配服务端 requestId 号段，不用于业务主键。
-- 号段大小由服务端 RequestIdRangeAllocator 按每次 nextval 的增量读取；
-- 服务重启后号段跳号属于预期行为，不保证多实例按时间严格排序。
CREATE SEQUENCE request_id_range_seq START WITH 1 INCREMENT BY 1;
