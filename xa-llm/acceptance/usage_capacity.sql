-- Private PG 17 scale fixture only. The caller supplies integer series coordinates.
-- The first 31 days have even traffic. Half the calls on the other days
-- go to one user, and agent1 owns half the roster (including inactive users).
WITH series AS (
    SELECT i, i / {rate} AS day_no, i % {rate} AS day_row,
           ('{prefix}'||i)::text AS uid, i % 20 AS kind
    FROM generate_series({start}::bigint,{end}::bigint) i
), samples AS (
    SELECT *, CASE WHEN '{prefix}'='burst' AND i%4=1 THEN 2001+((i/4)*17)%2000
                   WHEN day_no>=31 AND day_row%2=0 THEN 1
                   WHEN day_no>=31 THEN 1+((day_row/2)*17+day_no)%1800 ELSE 1+(i*17+day_no)%1800 END AS customer,
           {base}::bigint+day_no*86400000+(CASE WHEN day_no=61 THEN {today} ELSE 86400000 END)*day_row/{rate} AS ended,
           CASE kind WHEN 0 THEN 'interrupted' WHEN 1 THEN 'execution_error' ELSE 'completed' END AS outcome,
           CASE kind WHEN 2 THEN 'unpriced' WHEN 4 THEN 'incomplete' WHEN 5 THEN 'estimated' ELSE 'priced' END AS pricing,
           CASE kind WHEN 3 THEN 0 WHEN 6 THEN null ELSE 6000 END AS multiplier
    FROM series
), terms AS (
    SELECT *, 'c'||lpad(customer::text,4,'0') AS customer_id,
           CASE WHEN pricing='priced' THEN 29000000000 WHEN pricing='estimated' THEN 20000000000 END AS amount
    FROM samples
)
INSERT INTO llm.usage_calls (
    call_id,user_id,started,finished,duration,first_text,requested_model,model,streaming,input_bytes,
    message_id,task_id,submitted,worker,selection,host,instance,prior_host,prior_instance,
    upstream_status,upstream_request,upstream_model,local_channel,usage_type,stop,gateway_status,
    native_stop,verified,terminal,write_failed,outcome,reason,key_id,key_name,maker,requested_channel,
    channel_name,channel,applied_revision,entrypoint,desktop_maker,input,output,cache_read,cache_write,
    price_revision,input_price,output_price,read_price,write_price,pricing,amount,input_value,output_value,
    read_value,write_value,group_identity,group_id,group_name,multiplier_units,consumption_pricing,consumption_amount)
SELECT gen_random_uuid(),customer_id,ended-2100,ended,2100000000,1500000000,
       'deepseek-flash','deepseek-flash',true,5782,
       'msg_0123456789abcdef0123456789'||uid,'chat-project-rpc-bc15c673-162a-4aa0-a4f9-44a95ea257cc',true,
       'f9d2e40d-df8a-4b2b-85e5-'||lpad((i%200)::text,12,'0'),'reused','synthetic-remote-01','provider-instance-s0001',
       'synthetic-remote-01','provider-instance-s0001',200,'deepseek-flash','deepseek-flash','synthetic-local-channel',
       'subscription','end_turn',CASE WHEN kind=1 THEN 502 ELSE 200 END,true,kind>1,kind>1,false,outcome,
       CASE WHEN kind<2 THEN 'delivery' END,'pk_aeae1d8e-6df1-440e-824f-11cd0aa'||customer_id,'Sample client '||customer_id,
       'deepseek','lab-synthetic-channel','Synthetic Asia East','lab-synthetic-channel',42,'native',null,
       10000,CASE WHEN kind<>4 THEN 2000 END,CASE WHEN kind<>5 THEN 90000 END,CASE WHEN kind<>5 THEN 0 END,
       20261224,CASE WHEN kind<>2 THEN '1.000000' END,CASE WHEN kind<>2 THEN '5.000000' END,
       CASE WHEN kind<>2 THEN '0.100000' END,CASE WHEN kind<>2 THEN '1.250000' END,
       pricing,amount,CASE WHEN amount IS NOT NULL THEN 10000000000 END,CASE WHEN amount IS NOT NULL THEN 10000000000 END,
       CASE WHEN pricing='priced' THEN 9000000000 END,CASE WHEN pricing='priced' THEN 0 END,
       CASE WHEN kind<>6 THEN '514f193b-1214-463d-b621-918bd2788dc3'::uuid END,
       CASE WHEN kind<>6 THEN 'sample' END,CASE WHEN kind<>6 THEN 'Sample group' END,multiplier,
       CASE WHEN kind=3 THEN 'free' WHEN kind<>6 THEN pricing END,amount*multiplier::numeric
FROM terms;
