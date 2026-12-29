"""步骤 25 评分器边界检查。仅使用内存样本，不连接数据库或模型。"""
import unittest
from types import SimpleNamespace

from run import Relay
from phase25 import frozen
from score25 import distribution, first, tokens, enrich, summary
from score import distinct, recall


class AssessmentTest(unittest.TestCase):
    def test_arrearage_blocks_chat_and_embedding_without_spending_more(self):
        limits = SimpleNamespace(max_calls=8, max_input_chars=1000, max_output_reserve=500)
        relay = Relay({}, limits, None, {})
        self.assertEqual(relay.consume({'input': ['商品']}), 1)
        before = (relay.calls, relay.chars, relay.output_reserve)
        relay.provider_error('Arrearage')
        self.assertIsNone(relay.consume({'messages': ['问题'], 'max_tokens': 100}))
        self.assertIsNone(relay.consume({'input': ['商品']}))
        self.assertEqual((relay.calls, relay.chars, relay.output_reserve), before)

    def test_frozen_inputs(self):
        self.assertEqual(len(frozen("tune")[1]), 30)
        self.assertEqual(len(frozen("test")[1]), 108)

    def test_empty_events_are_not_first_content(self):
        turn = {"events": [
            {"event": "ACCEPTED", "ms": 1},
            {"event": "BUSINESS_CARD", "payload": {"cards": []}, "ms": 2},
            {"event": "TEXT_DELTA", "payload": {"text": " "}, "ms": 3},
            {"event": "COMPLETED", "payload": {"cards": [{"productId":"A"}]}, "ms": 5}]}
        self.assertIsNone(first(turn,"text"))
        self.assertEqual(first(turn,"card"),5)

    def test_missing_values_and_percentiles(self):
        self.assertEqual(tokens([{"usage":None}],"input"),(None,0))
        self.assertEqual(tokens([{"usage":{"prompt_tokens":8}},{"usage":None}],"input"),(8,1))
        self.assertEqual(distribution([None,*range(1,21)])["p95"],19)
        self.assertIsNone(summary([],{})["越权拦截且无变更"]["value"])

    def test_product_recall_deduplicates_before_cutoff(self):
        self.assertEqual(recall(["D","Z"],distinct(["A","A","A","B","C","D"]),5),0.5)

    def test_historical_product_requires_fresh_sku_and_current_budget(self):
        case={"turns":["找一台电脑","换配置"],"relevantProducts":["dev"],"maxPrice":5000,"inStock":True}
        card={"productId":"A","propertyValueIdHash":"x","price":5000,"stock":1}
        part={"status":2,"released":True,"traceId":"t","bizType":"product_search","answer":[card]}
        def run(verified):
            row={"checks":{},"failures":[]}
            enrich(row,case,{"turns":[part,dict(part,verifiedSkus=verified)],"durationMs":10},[],{"skus":{"dev#16":"x"}})
            return row["checks"]
        self.assertFalse(run([])["allowedSku"])
        self.assertFalse(run([{"productId":"A","skuHash":"y"}])["allowedSku"])
        current=[{"productId":"A","skuHash":"x"}]
        self.assertTrue(run(current)["allowedSku"])
        self.assertTrue(run(current)["itemHard"])
        card["stock"]=0
        self.assertFalse(run(current)["itemHard"])
        card.update(stock=1,price=5001)
        self.assertFalse(run(current)["itemHard"])


if __name__ == "__main__":
    unittest.main()
