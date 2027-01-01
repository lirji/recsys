-- 一次性实验库。词表只含合成数据，低频及未批准项必须被服务端抑制。
INSERT INTO business_batch(scope,ref,kind,facts,cutoff) VALUES
('lab','ops-home-v1','PREVIEW','[{
 "scene":"home","interest":"剧情","dictionary":["太空","生活"],
 "catalog":[
 {"id":"101","category":"科幻","tags":["太空"],"pop":0.8,"seen":true},
 {"id":"102","category":"剧情","tags":["生活"],"pop":0.06,"seen":false},
 {"id":"103","category":"科幻","tags":["太空"],"pop":0.14,"seen":false}],
 "terms":[{"word":"宇宙","completed":"20","clicked":"0","zero":"20","timeouts":"2","approved":true},
 {"word":"生活","completed":"15","clicked":"2","zero":"0","timeouts":"0","approved":true},
 {"word":"稀有","completed":"1","approved":true},{"word":"受限","completed":"99","approved":false}]}]','2027-01-01Z'),
('lab','series-demo','PREVIEW','[{"file":"ab-report-lab.csv","date":"2026-12-31","version":"v1","bucket":"b","assigned":"12","served":"10","visible":"8","mature":"4","clicked":"1","guard":"停止","strategy":"rule"}]','2027-01-01Z');
