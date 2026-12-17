grammar Cypher;
options { caseInsensitive = true; }
// 每次只接受一条查询。最短路径保留 IC13 距离合同，并支持路径、列表及端点返回。
statement : (query | shortestQuery | procedureQuery) ';'? EOF ;
// 只解析独立的命名只读过程；注册项及参数结构由planner单独校验。
procedureQuery : 'CALL' namespace=name '.' procedure=name '(' argument=PARAM ')' ;
shortestQuery : 'MATCH' start=node ',' finish=node ','
                path=name '=' 'SHORTESTPATH' '(' '(' startRef=name ')' shortestEdge '(' endRef=name ')' ')'
                'RETURN' shortestReturn (',' shortestReturn)* ;
shortestEdge : (incoming='<-' | '-') '[' (':' label=name ('|' ':'? alternatives+=name)*)? '*' ('..' maxHops=NUMBER)?
               ('{' pair (',' pair)* '}')? ']' (outgoing='->' | '-') ;
shortestReturn : ('LENGTH' '(' lengthRef=name ')'
                | function=('NODES' | 'RELATIONSHIPS') '(' listRef=name ')'
                | element=name | prop
                | 'CASE' nullRef=name 'IS' 'NULL' 'WHEN' 'TRUE' 'THEN' unreachable=NUMBER
                  'ELSE' 'LENGTH' '(' legacyLengthRef=name ')' 'END') ('AS' alias=name)? ;
query : matchClause+ 'RETURN' distinct='DISTINCT'? item (',' item)* ('ORDER' 'BY' orderItem (',' orderItem)*)? ('SKIP' skip=NUMBER)? ('LIMIT' limit=NUMBER)? ;
// 逗号模式共享当前 MATCH 的用边约束，不同 MATCH 仅共享变量绑定。
matchClause : 'MATCH' pattern (',' pattern)* ('WHERE' predicate)? ;
pattern : (path=name '=')? node (edge node)* ;
node : '(' var=name? (':' label=name)? ('{' pair (',' pair)* '}')? ')' ;
// 编译阶段校验箭头方向，并拒绝同一关系模式同时出现两个箭头。
edge : (incoming='<-' | '-') '[' var=name? (':' label=name ('|' ':'? alternatives+=name)*)? hopRange? ('{' pair (',' pair)* '}')? ']' (outgoing='->' | '-') ;
hopRange : '*' (lower=NUMBER ('..' upper=NUMBER?)? | '..' upper=NUMBER)? ;
pair : name ':' literal ;
// 显式分层表达 NOT > AND > OR 的优先级，括号可覆盖默认组合顺序。
predicate : disjunction ;
disjunction : conjunction ('OR' conjunction)* ;
conjunction : negation ('AND' negation)* ;
negation : (notOps+='NOT')* predicateAtom ;
predicateAtom : '(' predicate ')' | comparison | quantifiedPredicate | truth=('TRUE' | 'FALSE' | 'NULL') ;
quantifiedPredicate : quantifier=('ALL' | 'ANY' | 'NONE' | 'SINGLE') '(' local=name 'IN' listSource 'WHERE' predicate ')' ;
listSource : variable=name | function=('NODES' | 'RELATIONSHIPS') '(' path=name ')' ;
predicateValue : prop | 'LENGTH' '(' path=name ')' ;
comparison : left=predicateValue (op=('=' | '<>' | '<' | '<=' | '>' | '>=') (literal | right=predicateValue)
                   | 'IN' collection | 'IS' notNull='NOT'? 'NULL') ;
collection : '[' (literal (',' literal)*)? ']' | PARAM ;
literal : STR | NUMBER | PARAM ;
// 标签、属性和变量处按上下文识别名称；Order等合法映射名称不能因词法关键字而不可查询。
name : ID | 'CALL' | 'MATCH' | 'RETURN' | 'ORDER' | 'BY' | 'DISTINCT' | 'COUNT' | 'SUM' | 'AVG' | 'MIN' | 'MAX'
     | 'WHERE' | 'AND' | 'OR' | 'NOT' | 'IN' | 'SKIP' | 'AS' | 'ASC' | 'DESC' | 'LIMIT' | 'TOINTEGER' | 'SHORTESTPATH' | 'CASE' | 'IS' | 'NULL' | 'WHEN' | 'TRUE' | 'FALSE' | 'THEN' | 'ELSE' | 'LENGTH' | 'END' | 'ALL' | 'ANY' | 'NONE' | 'SINGLE' | 'NODES' | 'RELATIONSHIPS' ;
orderItem : orderValue direction=('ASC' | 'DESC')? ;
orderValue : orderKey | 'TOINTEGER' '(' orderKey ')' ;
orderKey : prop | name ;
item : expr ('AS' alias=name)? ;
expr : prop | element=name | 'LENGTH' '(' lengthRef=name ')'
     | function=('COUNT' | 'SUM' | 'AVG' | 'MIN' | 'MAX') '(' distinct='DISTINCT'? (var=name | prop | star='*') ')' ;
prop : var=name '.' key=name ;
PARAM : '$' [a-z_] [a-z_0-9]* ;
ID : [a-z_] [a-z_0-9]* ;
NUMBER : '-'? [0-9]+ ('.' [0-9]+)? ;
STR : '\'' (~['\\\r\n])* '\'' ;
WS : [ \t\r\n]+ -> skip ;
